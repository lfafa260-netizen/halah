/*
 * JNI bridge between the Kotlin facades (core/GuestMemory.kt, core/ArmCpu.kt)
 * and the pure-C guest engine (halah_engine.c).
 *
 * Ownership: GuestMemory creates the Engine and exposes its handle; ArmCpu
 * registers an API trap on it. The engine struct lives for the process
 * lifetime (the app runs a single machine), matching the previous Kotlin
 * objects' lifetime.
 *
 * State sync: the Kotlin facade fields are the visible CPU state. They are
 * pushed into the engine before a slice runs (sync_in) and pulled back when
 * the slice returns or an API trap fires (sync_out). The trap trampoline
 * therefore: syncs out -> calls the Kotlin vm_* dispatcher -> syncs in, so
 * host writes to registers/flags/halted (e.g. haltReason "exit") take effect
 * exactly as they did when the CPU was interpreted in Kotlin.
 */

#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "halah_engine.h"

static JavaVM *g_vm = NULL;

/* ArmCpu facade member IDs, cached on first trap registration. */
static jfieldID fid_r = NULL;
static jfieldID fid_thumb = NULL;
static jfieldID fid_flag_n = NULL;
static jfieldID fid_flag_z = NULL;
static jfieldID fid_flag_c = NULL;
static jfieldID fid_flag_v = NULL;
static jfieldID fid_halted = NULL;
static jfieldID fid_halt_reason = NULL;
static jfieldID fid_instructions = NULL;
static jfieldID fid_unsupported = NULL;
static jfieldID fid_unsupported_base = NULL;
static jmethodID mid_handle_api_trap = NULL;

/* Engine* -> ArmCpu global ref, for the trap trampoline lookup. */
typedef struct {
    Engine *eng;
    jobject cpu;
} TrapEntry;

#define MAX_TRAP_ENTRIES 16
static TrapEntry trap_entries[MAX_TRAP_ENTRIES];
static int trap_entry_count = 0;

static jobject lookup_trap_cpu(Engine *eng) {
    for (int i = 0; i < trap_entry_count; i++) {
        if (trap_entries[i].eng == eng) return trap_entries[i].cpu;
    }
    return NULL;
}

static JNIEnv *get_env(void) {
    JNIEnv *env = NULL;
    if (g_vm == NULL) return NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED) {
        (*g_vm)->AttachCurrentThread(g_vm, &env, NULL);
    }
    return env;
}

static void force_halt(Engine *eng) {
    CpuState st;
    engine_cpu_get(eng, &st);
    st.halted = 1;
    engine_cpu_set(eng, &st);
}

/* Engine -> Kotlin facade fields. */
static void sync_out(JNIEnv *env, jobject cpu, Engine *eng) {
    if (fid_r == NULL) return;
    CpuState st;
    engine_cpu_get(eng, &st);

    jobject rarr = (*env)->GetObjectField(env, cpu, fid_r);
    if (rarr != NULL) {
        jint tmp[16];
        for (int i = 0; i < 16; i++) tmp[i] = (jint)st.r[i];
        (*env)->SetIntArrayRegion(env, (jintArray)rarr, 0, 16, tmp);
        (*env)->DeleteLocalRef(env, rarr);
    }
    (*env)->SetBooleanField(env, cpu, fid_thumb, st.thumb ? JNI_TRUE : JNI_FALSE);
    (*env)->SetBooleanField(env, cpu, fid_flag_n, st.flag_n ? JNI_TRUE : JNI_FALSE);
    (*env)->SetBooleanField(env, cpu, fid_flag_z, st.flag_z ? JNI_TRUE : JNI_FALSE);
    (*env)->SetBooleanField(env, cpu, fid_flag_c, st.flag_c ? JNI_TRUE : JNI_FALSE);
    (*env)->SetBooleanField(env, cpu, fid_flag_v, st.flag_v ? JNI_TRUE : JNI_FALSE);
    (*env)->SetBooleanField(env, cpu, fid_halted, st.halted ? JNI_TRUE : JNI_FALSE);
    (*env)->SetLongField(env, cpu, fid_instructions, (jlong)st.instructions);

    jlong base = (*env)->GetLongField(env, cpu, fid_unsupported_base);
    (*env)->SetIntField(env, cpu, fid_unsupported,
                         (jint)(st.unsupported_total - (uint64_t)base));

    char buf[72];
    switch (st.halt_reason) {
        case HALT_GUEST_RETURNED:
            strcpy(buf, "guest returned");
            break;
        case HALT_EXIT:
            strcpy(buf, "exit");
            break;
        case HALT_PC0:
            strcpy(buf, "PC=0 (crash)");
            break;
        case HALT_SVC:
            /* Matches the old Kotlin format: decimal imm, hex PC. */
            snprintf(buf, sizeof(buf), "SVC %u di PC 0x%x",
                     st.halt_imm, st.halt_pc);
            break;
        case HALT_BKPT:
            snprintf(buf, sizeof(buf), "BKPT di PC 0x%x", st.halt_pc);
            break;
        default:
            buf[0] = '\0';
            break;
    }
    jstring js = (*env)->NewStringUTF(env, buf);
    if (js != NULL) {
        (*env)->SetObjectField(env, cpu, fid_halt_reason, js);
        (*env)->DeleteLocalRef(env, js);
    }
}

/* Kotlin facade fields -> engine. The engine owns the instruction and
 * unsupported counters, so sync_in never overwrites them (engine_cpu_set
 * ignores those fields). halt_reason is reverse-mapped from the Kotlin
 * string so values written by the host ("" / "exit" / ...) survive the round
 * trip while halted. */
static void sync_in(JNIEnv *env, jobject cpu, Engine *eng) {
    if (fid_r == NULL) return;
    CpuState st;
    memset(&st, 0, sizeof(st));

    jobject rarr = (*env)->GetObjectField(env, cpu, fid_r);
    if (rarr != NULL) {
        jint tmp[16];
        (*env)->GetIntArrayRegion(env, (jintArray)rarr, 0, 16, tmp);
        for (int i = 0; i < 16; i++) st.r[i] = (uint32_t)tmp[i];
        (*env)->DeleteLocalRef(env, rarr);
    }
    st.thumb = (*env)->GetBooleanField(env, cpu, fid_thumb) == JNI_TRUE;
    st.flag_n = (*env)->GetBooleanField(env, cpu, fid_flag_n) == JNI_TRUE;
    st.flag_z = (*env)->GetBooleanField(env, cpu, fid_flag_z) == JNI_TRUE;
    st.flag_c = (*env)->GetBooleanField(env, cpu, fid_flag_c) == JNI_TRUE;
    st.flag_v = (*env)->GetBooleanField(env, cpu, fid_flag_v) == JNI_TRUE;
    st.halted = (*env)->GetBooleanField(env, cpu, fid_halted) == JNI_TRUE;

    st.halt_reason = HALT_NONE;
    jstring js = (jstring)(*env)->GetObjectField(env, cpu, fid_halt_reason);
    if (js != NULL) {
        const char *s = (*env)->GetStringUTFChars(env, js, NULL);
        if (s != NULL) {
            if (strcmp(s, "guest returned") == 0) st.halt_reason = HALT_GUEST_RETURNED;
            else if (strcmp(s, "exit") == 0) st.halt_reason = HALT_EXIT;
            else if (strcmp(s, "PC=0 (crash)") == 0) st.halt_reason = HALT_PC0;
            else if (strncmp(s, "SVC ", 4) == 0) st.halt_reason = HALT_SVC;
            else if (strncmp(s, "BKPT", 4) == 0) st.halt_reason = HALT_BKPT;
            (*env)->ReleaseStringUTFChars(env, js, s);
        }
        (*env)->DeleteLocalRef(env, js);
    }
    engine_cpu_set(eng, &st);
}

/* Engine API-trap callback: runs on the guest thread inside runSlice. */
static void api_trap_trampoline(void *ctx, Engine *eng, uint32_t slot_offset) {
    (void)ctx;
    JNIEnv *env = get_env();
    jobject cpu = lookup_trap_cpu(eng);
    if (env == NULL || cpu == NULL || mid_handle_api_trap == NULL) {
        force_halt(eng);
        return;
    }
    sync_out(env, cpu, eng);
    if ((*env)->ExceptionCheck(env)) {
        force_halt(eng);
        return;
    }
    (*env)->CallVoidMethod(env, cpu, mid_handle_api_trap, (jint)slot_offset);
    if ((*env)->ExceptionCheck(env)) {
        /* Leave the exception pending: it propagates to the Kotlin caller of
         * runSlice, and the engine stops at the halt flag set here. */
        force_halt(eng);
        return;
    }
    sync_in(env, cpu, eng);
}

#define ENGINE_OF(handle) ((Engine *)(uintptr_t)(handle))

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}

/* ================= GuestMemory natives ================= */

JNIEXPORT jlong JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeCreate(
    JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jlong)(uintptr_t)engine_create();
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeDestroy(
    JNIEnv *env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    Engine *eng = ENGINE_OF(handle);
    for (int i = 0; i < trap_entry_count; i++) {
        if (trap_entries[i].eng == eng) {
            if (g_vm != NULL) {
                JNIEnv *e2 = get_env();
                if (e2 != NULL) (*e2)->DeleteGlobalRef(e2, trap_entries[i].cpu);
            }
            trap_entries[i] = trap_entries[trap_entry_count - 1];
            trap_entry_count--;
            break;
        }
    }
    engine_destroy(eng);
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeClear(
    JNIEnv *env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    engine_mem_clear(ENGINE_OF(handle));
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeProtectWord(
    JNIEnv *env, jobject thiz, jlong handle, jint addr, jint value) {
    (void)env;
    (void)thiz;
    engine_mem_protect_word(ENGINE_OF(handle), (uint32_t)addr, (uint32_t)value);
}

JNIEXPORT jint JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeRead8(
    JNIEnv *env, jobject thiz, jlong handle, jint addr) {
    (void)env;
    (void)thiz;
    return (jint)engine_mem_read8(ENGINE_OF(handle), (uint32_t)addr);
}

JNIEXPORT jint JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeRead16(
    JNIEnv *env, jobject thiz, jlong handle, jint addr) {
    (void)env;
    (void)thiz;
    return (jint)engine_mem_read16(ENGINE_OF(handle), (uint32_t)addr);
}

JNIEXPORT jint JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeRead32(
    JNIEnv *env, jobject thiz, jlong handle, jint addr) {
    (void)env;
    (void)thiz;
    return (jint)engine_mem_read32(ENGINE_OF(handle), (uint32_t)addr);
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeWrite8(
    JNIEnv *env, jobject thiz, jlong handle, jint addr, jint value) {
    (void)env;
    (void)thiz;
    engine_mem_write8(ENGINE_OF(handle), (uint32_t)addr, (uint32_t)value);
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeWrite16(
    JNIEnv *env, jobject thiz, jlong handle, jint addr, jint value) {
    (void)env;
    (void)thiz;
    engine_mem_write16(ENGINE_OF(handle), (uint32_t)addr, (uint32_t)value);
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeWrite32(
    JNIEnv *env, jobject thiz, jlong handle, jint addr, jint value) {
    (void)env;
    (void)thiz;
    engine_mem_write32(ENGINE_OF(handle), (uint32_t)addr, (uint32_t)value);
}

JNIEXPORT jbyteArray JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeReadBytes(
    JNIEnv *env, jobject thiz, jlong handle, jint addr, jint length) {
    (void)thiz;
    uint32_t len = length > 0 ? (uint32_t)length : 0u;
    uint8_t *buf = (uint8_t *)calloc(len > 0 ? len : 1u, 1);
    if (buf == NULL) return (*env)->NewByteArray(env, (jsize)len);
    engine_mem_read_bytes(ENGINE_OF(handle), (uint32_t)addr, buf, len);
    jbyteArray out = (*env)->NewByteArray(env, (jsize)len);
    if (out != NULL) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)len, (const jbyte *)buf);
    }
    free(buf);
    return out;
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeWriteBytes(
    JNIEnv *env, jobject thiz, jlong handle, jint addr,
    jbyteArray src, jint offset, jint length) {
    (void)thiz;
    uint32_t len = length > 0 ? (uint32_t)length : 0u;
    if (len == 0u) return;
    uint8_t *buf = (uint8_t *)malloc(len);
    if (buf == NULL) return;
    (*env)->GetByteArrayRegion(env, src, offset, (jsize)len, (jbyte *)buf);
    if (!(*env)->ExceptionCheck(env)) {
        engine_mem_write_bytes(ENGINE_OF(handle), (uint32_t)addr, buf, len);
    }
    free(buf);
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeFillZero(
    JNIEnv *env, jobject thiz, jlong handle, jint addr, jint length) {
    (void)env;
    (void)thiz;
    if (length > 0) {
        engine_mem_fill_zero(ENGINE_OF(handle), (uint32_t)addr, (uint32_t)length);
    }
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeReadShorts(
    JNIEnv *env, jobject thiz, jlong handle, jint addr, jshortArray out) {
    (void)thiz;
    jsize count = (*env)->GetArrayLength(env, out);
    if (count <= 0) return;
    int16_t *buf = (int16_t *)malloc((size_t)count * sizeof(int16_t));
    if (buf == NULL) return;
    engine_mem_read_shorts(ENGINE_OF(handle), (uint32_t)addr, buf, (uint32_t)count);
    (*env)->SetShortArrayRegion(env, out, 0, count, buf);
    free(buf);
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeWriteShorts(
    JNIEnv *env, jobject thiz, jlong handle, jint addr, jshortArray src) {
    (void)thiz;
    jsize count = (*env)->GetArrayLength(env, src);
    if (count <= 0) return;
    int16_t *buf = (int16_t *)malloc((size_t)count * sizeof(int16_t));
    if (buf == NULL) return;
    (*env)->GetShortArrayRegion(env, src, 0, count, buf);
    if (!(*env)->ExceptionCheck(env)) {
        engine_mem_write_shorts(ENGINE_OF(handle), (uint32_t)addr, buf, (uint32_t)count);
    }
    free(buf);
}

/* ================= 2D surface natives ================= */

JNIEXPORT jintArray JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeCompose(
    JNIEnv *env, jobject thiz, jlong handle,
    jintArray argb, jintArray prev, jint sw, jint sh, jboolean full_clear,
    jintArray xs, jintArray ys, jintArray ws, jintArray hs,
    jintArray addrs, jintArray keys, jintArray alphas) {
    (void)thiz;
    Engine *eng = ENGINE_OF(handle);
    jsize count = (*env)->GetArrayLength(env, xs);
    ComposeLayer *layers = NULL;
    if (count > 0) {
        layers = (ComposeLayer *)malloc((size_t)count * sizeof(ComposeLayer));
        jint *tmp = (jint *)malloc((size_t)count * sizeof(jint));
        if (layers == NULL || tmp == NULL) {
            free(layers);
            free(tmp);
            return NULL;
        }
        jintArray arrays[7];
        arrays[0] = xs;
        arrays[1] = ys;
        arrays[2] = ws;
        arrays[3] = hs;
        arrays[4] = addrs;
        arrays[5] = keys;
        arrays[6] = alphas;
        for (int a = 0; a < 7; a++) {
            (*env)->GetIntArrayRegion(env, arrays[a], 0, count, tmp);
            if ((*env)->ExceptionCheck(env)) {
                free(tmp);
                free(layers);
                return NULL;
            }
            for (jsize i = 0; i < count; i++) {
                switch (a) {
                    case 0: layers[i].x = tmp[i]; break;
                    case 1: layers[i].y = tmp[i]; break;
                    case 2: layers[i].w = (uint32_t)tmp[i]; break;
                    case 3: layers[i].h = (uint32_t)tmp[i]; break;
                    case 4: layers[i].addr = (uint32_t)tmp[i]; break;
                    case 5: layers[i].key = tmp[i]; break;
                    default: layers[i].alpha = (uint32_t)tmp[i]; break;
                }
            }
        }
        free(tmp);
    }

    int32_t *argb_ptr = (int32_t *)(*env)->GetPrimitiveArrayCritical(env, argb, NULL);
    int32_t *prev_ptr = NULL;
    if (prev != NULL) {
        prev_ptr = (int32_t *)(*env)->GetPrimitiveArrayCritical(env, prev, NULL);
    }
    uint32_t first = 0, last = 0;
    int changed = 0;
    if (argb_ptr != NULL) {
        changed = engine_compose(eng, argb_ptr, prev_ptr, (uint32_t)sw, (uint32_t)sh,
                                 full_clear == JNI_TRUE, layers, (uint32_t)count,
                                 &first, &last);
    }
    if (prev != NULL && prev_ptr != NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, prev, prev_ptr, JNI_ABORT);
    }
    if (argb_ptr != NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, argb, argb_ptr, 0);
    }
    free(layers);

    jintArray out = (*env)->NewIntArray(env, 3);
    if (out != NULL) {
        jint tmp[3];
        tmp[0] = changed ? 1 : 0;
        tmp[1] = (jint)first;
        tmp[2] = (jint)last;
        (*env)->SetIntArrayRegion(env, out, 0, 3, tmp);
    }
    return out;
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeBlit565(
    JNIEnv *env, jobject thiz, jlong handle,
    jint dst, jint dst_stride, jint src, jint src_stride,
    jint dx, jint dy, jint sx, jint sy, jint w, jint h, jint key, jint alpha) {
    (void)env;
    (void)thiz;
    engine_blit565(ENGINE_OF(handle), (uint32_t)dst, (uint32_t)dst_stride,
                   (uint32_t)src, (uint32_t)src_stride,
                   (uint32_t)dx, (uint32_t)dy, (uint32_t)sx, (uint32_t)sy,
                   (uint32_t)w, (uint32_t)h, key, (uint32_t)alpha);
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeFill565(
    JNIEnv *env, jobject thiz, jlong handle,
    jint addr, jint stride, jint x, jint y, jint w, jint h, jint color) {
    (void)env;
    (void)thiz;
    engine_fill565(ENGINE_OF(handle), (uint32_t)addr, (uint32_t)stride,
                   (uint32_t)x, (uint32_t)y, (uint32_t)w, (uint32_t)h,
                   (uint32_t)color);
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativeMirror565(
    JNIEnv *env, jobject thiz, jlong handle,
    jint dst, jint dst_stride, jint src, jint src_stride,
    jint dx, jint dy, jint sx, jint sy, jint w, jint h) {
    (void)env;
    (void)thiz;
    engine_mirror565(ENGINE_OF(handle), (uint32_t)dst, (uint32_t)dst_stride,
                     (uint32_t)src, (uint32_t)src_stride,
                     (uint32_t)dx, (uint32_t)dy, (uint32_t)sx, (uint32_t)sy,
                     (uint32_t)w, (uint32_t)h);
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_GuestMemory_nativePushRect(
    JNIEnv *env, jobject thiz, jlong handle,
    jint addr, jint dst_stride, jshortArray src, jint src_stride,
    jint x, jint y, jint w, jint h) {
    (void)thiz;
    int16_t *buf = (int16_t *)(*env)->GetPrimitiveArrayCritical(env, src, NULL);
    if (buf != NULL) {
        engine_push_shorts_rect(ENGINE_OF(handle), (uint32_t)addr,
                                (uint32_t)dst_stride, buf, (uint32_t)src_stride,
                                (uint32_t)x, (uint32_t)y, (uint32_t)w, (uint32_t)h);
        (*env)->ReleasePrimitiveArrayCritical(env, src, buf, JNI_ABORT);
    }
}

/* ================= ArmCpu natives ================= */

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_ArmCpu_nativeRegisterTrap(
    JNIEnv *env, jobject thiz, jlong handle) {
    Engine *eng = ENGINE_OF(handle);

    if (fid_r == NULL) {
        jclass cls = (*env)->GetObjectClass(env, thiz);
        if (cls == NULL) return;
        fid_r = (*env)->GetFieldID(env, cls, "r", "[I");
        fid_thumb = (*env)->GetFieldID(env, cls, "thumb", "Z");
        fid_flag_n = (*env)->GetFieldID(env, cls, "flagN", "Z");
        fid_flag_z = (*env)->GetFieldID(env, cls, "flagZ", "Z");
        fid_flag_c = (*env)->GetFieldID(env, cls, "flagC", "Z");
        fid_flag_v = (*env)->GetFieldID(env, cls, "flagV", "Z");
        fid_halted = (*env)->GetFieldID(env, cls, "halted", "Z");
        fid_halt_reason = (*env)->GetFieldID(env, cls, "haltReason", "Ljava/lang/String;");
        fid_instructions = (*env)->GetFieldID(env, cls, "instructions", "J");
        fid_unsupported = (*env)->GetFieldID(env, cls, "unsupported", "I");
        fid_unsupported_base = (*env)->GetFieldID(env, cls, "unsupportedBase", "J");
        mid_handle_api_trap = (*env)->GetMethodID(env, cls, "handleApiTrap", "(I)V");
        (*env)->DeleteLocalRef(env, cls);
        if (fid_r == NULL || mid_handle_api_trap == NULL) return;
    }

    jobject existing = lookup_trap_cpu(eng);
    if (existing == NULL && trap_entry_count < MAX_TRAP_ENTRIES) {
        jobject gref = (*env)->NewGlobalRef(env, thiz);
        trap_entries[trap_entry_count].eng = eng;
        trap_entries[trap_entry_count].cpu = gref;
        trap_entry_count++;
    }
    engine_set_api_trap(eng, api_trap_trampoline, eng);
}

JNIEXPORT jint JNICALL Java_com_halah_vxpemu_core_ArmCpu_nativeRunSlice(
    JNIEnv *env, jobject thiz, jlong handle, jint max_instructions) {
    Engine *eng = ENGINE_OF(handle);
    sync_in(env, thiz, eng);
    int n = engine_run_slice(eng, max_instructions);
    sync_out(env, thiz, eng);
    return (jint)n;
}

JNIEXPORT void JNICALL Java_com_halah_vxpemu_core_ArmCpu_nativeCpuReset(
    JNIEnv *env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    engine_cpu_reset(ENGINE_OF(handle));
}

JNIEXPORT jlongArray JNICALL Java_com_halah_vxpemu_core_ArmCpu_nativeUnsupInfo(
    JNIEnv *env, jobject thiz, jlong handle) {
    (void)thiz;
    CpuState st;
    engine_cpu_get(ENGINE_OF(handle), &st);
    jlongArray out = (*env)->NewLongArray(env, 3);
    if (out != NULL) {
        jlong tmp[3];
        tmp[0] = (jlong)st.unsupported_kind;
        tmp[1] = (jlong)st.unsupported_pc;
        tmp[2] = (jlong)st.unsupported_total;
        (*env)->SetLongArrayRegion(env, out, 0, 3, tmp);
    }
    return out;
}
