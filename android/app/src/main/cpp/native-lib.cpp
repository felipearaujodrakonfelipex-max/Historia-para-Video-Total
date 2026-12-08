#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <chrono>
#include <cstdint>
#include <limits>
#include <mutex>
#include <string>
#include <vector>
#include "stable-diffusion.h"

namespace {
std::mutex g_mutex;
sd_ctx_t* g_context = nullptr;
std::string g_model_path;
JavaVM* g_vm = nullptr;

struct ProgressBridge {
    JNIEnv* env;
    jclass engine_class;
    jmethodID method;
    JavaVM* vm;
    std::chrono::steady_clock::time_point started;
};

void native_log(enum sd_log_level_t level, const char* text, void* userdata) {
    if (!userdata || !text || level < SD_LOG_VERBOSE) return;
    auto* bridge = static_cast<ProgressBridge*>(userdata);
    if (!bridge->vm || !bridge->engine_class || !bridge->method) return;

    JNIEnv* env = nullptr;
    bool attached = false;
    const jint state = bridge->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (state == JNI_EDETACHED) {
        if (bridge->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    } else if (state != JNI_OK) {
        return;
    }

    jstring stage = env->NewStringUTF("loading");
    jstring detail = env->NewStringUTF(text);
    const auto elapsed = std::chrono::duration<float>(
        std::chrono::steady_clock::now() - bridge->started).count();
    if (stage && detail) {
        env->CallStaticVoidMethod(bridge->engine_class, bridge->method,
            stage, 0, 0, detail, static_cast<jlong>(0), static_cast<jfloat>(elapsed));
    }
    if (stage) env->DeleteLocalRef(stage);
    if (detail) env->DeleteLocalRef(detail);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) bridge->vm->DetachCurrentThread();
}

void native_progress(const sd_generation_progress_t* progress, void* userdata) {
    if (!progress || !userdata) return;
    auto* bridge = static_cast<ProgressBridge*>(userdata);
    if (!bridge->env || !bridge->method) return;
    jstring stage = bridge->env->NewStringUTF(progress->stage ? progress->stage : "processing");
    jstring detail = bridge->env->NewStringUTF(progress->detail ? progress->detail : "");
    jlong bytes_processed = 0;
    jfloat elapsed_seconds = 0.0f;
    if (progress->stage && std::string(progress->stage) == "loading" && progress->stage_data) {
        const auto* loading = static_cast<const sd_loading_progress_t*>(progress->stage_data);
        bytes_processed = static_cast<jlong>(loading->bytes_processed);
        elapsed_seconds = static_cast<jfloat>(loading->elapsed_seconds);
    }
    if (stage && detail) {
        bridge->env->CallStaticVoidMethod(bridge->engine_class, bridge->method,
            stage, static_cast<jint>(progress->completed), static_cast<jint>(progress->total),
            detail, bytes_processed, elapsed_seconds);
    }
    if (stage) bridge->env->DeleteLocalRef(stage);
    if (detail) bridge->env->DeleteLocalRef(detail);
    if (bridge->env->ExceptionCheck()) bridge->env->ExceptionClear();
}

void throw_java(JNIEnv* env, const std::string& message) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls) env->ThrowNew(cls, message.c_str());
}

void release_context() {
    if (g_context) {
        sd_ctx_free(g_context);
        g_context = nullptr;
    }
    g_model_path.clear();
}

bool ensure_context(const std::string& model_path, std::string& error) {
    if (g_context && g_model_path == model_path) return true;
    release_context();

    sd_ctx_opt_t* options = sd_ctx_opt_create();
    if (!options) {
        error = "Não foi possível reservar memória para o motor de imagens.";
        return false;
    }
    sd_status_t status = sd_opt_set_string(options, "model_path", model_path.c_str());
    if (status == SD_STATUS_OK) status = sd_opt_set_int(options, "n_threads", 6);
    if (status == SD_STATUS_OK) status = sd_opt_set_bool(options, "enable_mmap", true);
    if (status == SD_STATUS_OK) status = sd_ctx_create(options, &g_context);
    sd_opt_free(options);
    if (status != SD_STATUS_OK || !g_context) {
        error = sd_get_last_error() ? sd_get_last_error() : "Falha ao carregar o checkpoint.";
        release_context();
        return false;
    }
    g_model_path = model_path;
    return true;
}
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_historiavideototal_ImageGenerationEngine_nativeGenerate(
    JNIEnv* env, jclass, jstring model_path_value, jstring prompt_value,
    jint width, jint height, jint steps, jlong seed) {
    const char* model_chars = env->GetStringUTFChars(model_path_value, nullptr);
    const char* prompt_chars = env->GetStringUTFChars(prompt_value, nullptr);
    if (!model_chars || !prompt_chars) {
        if (model_chars) env->ReleaseStringUTFChars(model_path_value, model_chars);
        if (prompt_chars) env->ReleaseStringUTFChars(prompt_value, prompt_chars);
        throw_java(env, "Não foi possível ler o caminho do modelo ou a descrição da cena.");
        return nullptr;
    }
    const std::string model_path(model_chars);
    const std::string prompt(prompt_chars);
    env->ReleaseStringUTFChars(model_path_value, model_chars);
    env->ReleaseStringUTFChars(prompt_value, prompt_chars);

    if (width < 256 || height < 256 || width > 768 || height > 768 || steps < 1 || steps > 40) {
        throw_java(env, "Parâmetros de geração de imagem fora do limite permitido.");
        return nullptr;
    }

    std::lock_guard<std::mutex> lock(g_mutex);
    std::string error;

    // sd_ctx_create() loads the checkpoint before a context exists, so the
    // per-context progress callback cannot observe this first and longest phase.
    // Bridge the library log callback during context creation to keep the Android
    // worker informed instead of leaving its status frozen at the initial 3%.
    jclass local_engine_class = env->FindClass("org/historiavideototal/ImageGenerationEngine");
    jclass global_engine_class = local_engine_class
        ? static_cast<jclass>(env->NewGlobalRef(local_engine_class)) : nullptr;
    if (local_engine_class) env->DeleteLocalRef(local_engine_class);
    jmethodID log_method = global_engine_class
        ? env->GetStaticMethodID(global_engine_class, "onNativeProgress",
            "(Ljava/lang/String;IILjava/lang/String;JF)V") : nullptr;
    ProgressBridge load_bridge{env, global_engine_class, log_method, g_vm,
        std::chrono::steady_clock::now()};
    if (global_engine_class && log_method && g_vm) {
        sd_set_log_callback(native_log, &load_bridge, false);
    }

    const bool context_ready = ensure_context(model_path, error);
    // Clearing the global callback waits for any in-flight callback before the
    // stack-backed bridge and global class reference are released.
    sd_set_log_callback(nullptr, nullptr, false);
    if (global_engine_class) env->DeleteGlobalRef(global_engine_class);
    if (!context_ready) {
        throw_java(env, error);
        return nullptr;
    }

    sd_img_gen_opt_t* image_options = sd_img_gen_opt_create();
    sd_result_t* result = nullptr;
    if (!image_options) {
        throw_java(env, "Não foi possível criar a solicitação de geração.");
        return nullptr;
    }

    sd_status_t status = sd_opt_set_string(image_options, "prompt", prompt.c_str());
    if (status == SD_STATUS_OK) status = sd_opt_set_int(image_options, "width", width);
    if (status == SD_STATUS_OK) status = sd_opt_set_int(image_options, "height", height);
    if (status == SD_STATUS_OK) status = sd_opt_set_int(image_options, "seed", seed);
    if (status == SD_STATUS_OK) status = sd_opt_set_int(image_options, "sample.steps", steps);
    if (status == SD_STATUS_OK) status = sd_opt_set_string(image_options, "sample.method", "euler");

    ProgressBridge bridge{env, env->FindClass("org/historiavideototal/ImageGenerationEngine"), nullptr, g_vm, std::chrono::steady_clock::now()};
    if (bridge.engine_class) {
        bridge.method = env->GetStaticMethodID(bridge.engine_class, "onNativeProgress",
            "(Ljava/lang/String;IILjava/lang/String;JF)V");
    }
    sd_progress_options_t progress_options{};
    progress_options.console_progress = false;
    progress_options.preview.mode = "none";
    if (status == SD_STATUS_OK) {
        status = sd_ctx_set_progress_callback(g_context, native_progress, &bridge, &progress_options);
    }
    if (status == SD_STATUS_OK) status = sd_generate_image(g_context, image_options, &result);
    sd_ctx_set_progress_callback(g_context, nullptr, nullptr, nullptr);
    if (bridge.engine_class) env->DeleteLocalRef(bridge.engine_class);
    sd_opt_free(image_options);

    if (status != SD_STATUS_OK || !result || sd_result_get_image_count(result) < 1) {
        error = sd_get_last_error() ? sd_get_last_error() : "O motor não conseguiu gerar a imagem desta cena.";
        sd_result_free(result);
        throw_java(env, error);
        return nullptr;
    }

    const sd_tensor_t* image = sd_result_get_image(result, 0);
    if (!image || sd_tensor_type(image) != SD_TENSOR_U8 || sd_tensor_rank(image) != 3 ||
        sd_tensor_dim(image, 0) != 3 || sd_tensor_dim(image, 1) != width || sd_tensor_dim(image, 2) != height) {
        sd_result_free(result);
        throw_java(env, "O motor retornou uma imagem em formato inesperado.");
        return nullptr;
    }

    const size_t bytes = sd_tensor_byte_size(image);
    const size_t expected = static_cast<size_t>(width) * static_cast<size_t>(height) * 3;
    const auto* pixels = static_cast<const uint8_t*>(sd_tensor_data(image));
    if (!pixels || bytes != expected || bytes > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        sd_result_free(result);
        throw_java(env, "A imagem gerada possui dimensões inválidas.");
        return nullptr;
    }

    jbyteArray output = env->NewByteArray(static_cast<jsize>(bytes));
    if (output) env->SetByteArrayRegion(output, 0, static_cast<jsize>(bytes), reinterpret_cast<const jbyte*>(pixels));
    sd_result_free(result);
    if (!output) throw_java(env, "Não foi possível transferir a imagem gerada para o Android.");
    return output;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_org_historiavideototal_ImageGenerationEngine_nativeRelease(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    release_context();
}
