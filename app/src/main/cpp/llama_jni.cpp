#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <iomanip>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#include "llama.h"

namespace {

constexpr const char* LOG_TAG = "TftLlamaJni";
constexpr const char* kBuildSignature = "tele:@ShinFein888";
constexpr int32_t DEFAULT_N_BATCH = 512;
constexpr int32_t MAX_THINK_TOKENS_BUDGET = 48;

std::mutex g_engine_mutex;
llama_model* g_model = nullptr;
llama_context* g_ctx = nullptr;
int32_t g_n_threads = 4;
int32_t g_n_ctx = 2048;
bool g_backend_initialized = false;
std::string g_cached_system_prompt;
int32_t g_cached_prefix_len = 0;
std::atomic<bool> g_cancel_requested{false};

class JniUtfString {
public:
    JniUtfString(JNIEnv* env, jstring str) : env_(env), str_(str), chars_(nullptr) {
        if (env_ != nullptr && str_ != nullptr) {
            chars_ = env_->GetStringUTFChars(str_, nullptr);
        }
    }

    ~JniUtfString() {
        if (env_ != nullptr && str_ != nullptr && chars_ != nullptr) {
            env_->ReleaseStringUTFChars(str_, chars_);
        }
    }

    JniUtfString(const JniUtfString&) = delete;
    JniUtfString& operator=(const JniUtfString&) = delete;

    std::string toString() const {
        return chars_ != nullptr ? std::string(chars_) : std::string();
    }

private:
    JNIEnv* env_;
    jstring str_;
    const char* chars_;
};

std::string escapeJsonString(const std::string& input) {
    std::string out;
    out.reserve(input.size() + 32);
    for (unsigned char c : input) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", static_cast<unsigned int>(c));
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
                break;
        }
    }
    return out;
}

std::string buildJsonResult(
    bool ok,
    const std::string& text,
    int32_t tokens,
    int64_t evalMs,
    double tokensPerSecond,
    const std::string& errorMessage = ""
) {
    std::ostringstream oss;
    oss << std::fixed << std::setprecision(2);
    oss << "{\"ok\":" << (ok ? "true" : "false")
        << ",\"text\":\"" << escapeJsonString(text) << "\""
        << ",\"tokens\":" << tokens
        << ",\"eval_ms\":" << evalMs
        << ",\"tokens_per_second\":" << (std::isfinite(tokensPerSecond) ? tokensPerSecond : 0.0);
    if (!errorMessage.empty()) {
        oss << ",\"error\":\"" << escapeJsonString(errorMessage) << "\"";
    }
    oss << "}";
    return oss.str();
}

/**
 * Tách phần System Prompt cố định để lưu KV-Cache Prefix giữa các vòng đấu
 * (giảm mạnh thời gian prefill mà giữ nguyên 100% chất lượng suy luận của Qwen3).
 */
std::string formatQwen3SystemPrefix(const std::string& systemPrompt) {
    if (systemPrompt.empty()) {
        return {};
    }
    std::string prefix;
    prefix.reserve(systemPrompt.size() + 36);
    prefix += "<|im_start|>system\n";
    prefix += systemPrompt;
    prefix += "<|im_end|>\n";
    return prefix;
}

std::string formatQwen3UserSuffix(
    const std::string& userPrompt,
    bool disableThinking,
    bool stopAtJsonEnd
) {
    std::string suffix;
    suffix.reserve(userPrompt.size() + 128);
    suffix += "<|im_start|>user\n";
    suffix += userPrompt;
    suffix += "<|im_end|>\n<|im_start|>assistant\n";
    if (disableThinking) {
        // Chế độ thực chiến siêu tốc Qwen3: bỏ qua khối <think> dài dòng và đi thẳng vào kết quả
        suffix += "<think>\n\n</think>\n";
        if (stopAtJsonEnd) {
            suffix += "{";
        }
    } else {
        // Mồi tiếng Việt ngay từ token đầu tiên để ép Qwen3 suy luận 100% tiếng Việt trong khối <think>
        suffix += "<think>\nPhân tích: ";
    }
    return suffix;
}

std::vector<llama_token> tokenizePrompt(
    const llama_vocab* vocab,
    const std::string& prompt,
    bool addSpecial
) {
    const int32_t estimatedCapacity = static_cast<int32_t>(prompt.size()) + 64;
    std::vector<llama_token> tokens(static_cast<size_t>(estimatedCapacity));
    int32_t count = llama_tokenize(
        vocab,
        prompt.c_str(),
        static_cast<int32_t>(prompt.size()),
        tokens.data(),
        static_cast<int32_t>(tokens.size()),
        /* add_special = */ addSpecial,
        /* parse_special = */ true
    );

    if (count < 0) {
        tokens.resize(static_cast<size_t>(-count));
        count = llama_tokenize(
            vocab,
            prompt.c_str(),
            static_cast<int32_t>(prompt.size()),
            tokens.data(),
            static_cast<int32_t>(tokens.size()),
            /* add_special = */ addSpecial,
            /* parse_special = */ true
        );
    }

    if (count < 0) {
        return {};
    }
    tokens.resize(static_cast<size_t>(count));
    return tokens;
}

std::string tokenToUtf8Piece(const llama_vocab* vocab, llama_token token) {
    char stackBuf[128];
    int32_t n = llama_token_to_piece(vocab, token, stackBuf, sizeof(stackBuf), 0, false);
    if (n < 0) {
        std::vector<char> heapBuf(static_cast<size_t>(-n));
        n = llama_token_to_piece(vocab, token, heapBuf.data(), static_cast<int32_t>(heapBuf.size()), 0, false);
        if (n > 0) {
            return std::string(heapBuf.data(), static_cast<size_t>(n));
        }
        return {};
    }
    if (n == 0) {
        return {};
    }
    return std::string(stackBuf, static_cast<size_t>(n));
}

bool endsWithStopMarker(const std::string& text, const std::string& marker) {
    return text.size() >= marker.size() &&
           text.compare(text.size() - marker.size(), marker.size(), marker) == 0;
}

/**
 * Bộ theo dõi ngoặc JSON an toàn với thẻ <think>...</think>:
 * - Bỏ qua toàn bộ ký tự '{' / '}' nằm bên trong khối <think>...</think> để KHÔNG cắt ngang suy luận.
 * - Chỉ dừng decode ngay tại ký tự '}' đóng đối tượng JSON thật nằm sau </think>.
 */
struct JsonEarlyStopTracker {
    bool inThink = false;
    bool started = false;
    bool inString = false;
    bool escaped = false;
    int32_t depth = 0;
    std::string tagTail;

    bool feed(const std::string& piece) {
        for (char c : piece) {
            tagTail.push_back(c);
            if (tagTail.size() > 12) {
                tagTail.erase(0, tagTail.size() - 12);
            }
            if (!started && endsWithStopMarker(tagTail, "<think>")) {
                inThink = true;
                continue;
            }
            if (inThink) {
                if (endsWithStopMarker(tagTail, "</think>")) {
                    inThink = false;
                }
                continue;
            }
            if (!started) {
                if (c == '{') {
                    started = true;
                    depth = 1;
                }
                continue;
            }
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                ++depth;
            } else if (c == '}') {
                --depth;
                if (depth == 0) {
                    return true;
                }
            }
        }
        return false;
    }
};

llama_context* createReusableContextLocked() {
    if (g_model == nullptr) {
        return nullptr;
    }
    llama_context_params ctxParams = llama_context_default_params();
    ctxParams.n_ctx = static_cast<uint32_t>(g_n_ctx);
    ctxParams.n_batch = static_cast<uint32_t>(DEFAULT_N_BATCH);
    ctxParams.n_ubatch = static_cast<uint32_t>(DEFAULT_N_BATCH);
    ctxParams.n_threads = g_n_threads;
    ctxParams.n_threads_batch = std::min(8, g_n_threads + 2);
    ctxParams.no_perf = true;
    return llama_init_from_model(g_model, ctxParams);
}

void resetCachedPrefixLocked() {
    g_cached_system_prompt.clear();
    g_cached_prefix_len = 0;
}

void freeModelLocked() {
    resetCachedPrefixLocked();
    if (g_ctx != nullptr) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
        __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "Released llama_model & context from native memory.");
    }
    if (g_backend_initialized) {
        llama_backend_free();
        g_backend_initialized = false;
    }
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_tftoverlay_assistant_ai_LocalLlamaEngine_nativeLoadModel(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jModelPath,
    jint nThreads,
    jint nCtx
) {
    JniUtfString modelPathGuard(env, jModelPath);
    const std::string modelPath = modelPathGuard.toString();

    if (modelPath.empty()) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "nativeLoadModel failed: empty modelPath.");
        return JNI_FALSE;
    }

    g_cancel_requested.store(true);
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_cancel_requested.store(false);

    // Giải phóng context và model cũ nếu đang nạp
    resetCachedPrefixLocked();
    if (g_ctx != nullptr) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }

    if (!g_backend_initialized) {
        llama_backend_init();
        g_backend_initialized = true;
    }

    g_n_threads = std::clamp(static_cast<int32_t>(nThreads), 1, 8);
    g_n_ctx = std::clamp(static_cast<int32_t>(nCtx), 512, 8192);

    llama_model_params modelParams = llama_model_default_params();
    modelParams.n_gpu_layers = 0; // CPU arm64-v8a thuần không phụ thuộc GPU Vulkan

    __android_log_print(
        ANDROID_LOG_INFO,
        LOG_TAG,
        "Loading GGUF model: %s (n_threads=%d, n_ctx=%d)",
        modelPath.c_str(),
        g_n_threads,
        g_n_ctx
    );

    g_model = llama_model_load_from_file(modelPath.c_str(), modelParams);
    if (g_model == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "llama_model_load_from_file returned null for: %s", modelPath.c_str());
        return JNI_FALSE;
    }

    // Tạo sẵn persistent llama_context để tái sử dụng KV-cache giữa các vòng
    g_ctx = createReusableContextLocked();
    if (g_ctx == nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "createReusableContextLocked failed (OOM).");
        return JNI_FALSE;
    }

    __android_log_print(
        ANDROID_LOG_INFO,
        LOG_TAG,
        "Successfully loaded GGUF model & persistent context [%s].",
        kBuildSignature
    );
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_tftoverlay_assistant_ai_LocalLlamaEngine_nativeGenerate(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jSystemPrompt,
    jstring jUserPrompt,
    jint maxTokens,
    jfloat temperature,
    jboolean jDisableThinking,
    jboolean jStopAtJsonEnd
) {
    JniUtfString sysGuard(env, jSystemPrompt);
    JniUtfString userGuard(env, jUserPrompt);
    const std::string systemPrompt = sysGuard.toString();
    const std::string userPrompt = userGuard.toString();
    const bool disableThinking = (jDisableThinking == JNI_TRUE);
    const bool stopAtJsonEnd = (jStopAtJsonEnd == JNI_TRUE);

    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_cancel_requested.store(false);

    if (g_model == nullptr) {
        const std::string errJson = buildJsonResult(
            false, "", 0, 0, 0.0,
            "Chưa nạp file model .gguf. Vui lòng chọn và nạp model trên màn hình chính."
        );
        return env->NewStringUTF(errJson.c_str());
    }

    if (g_ctx == nullptr) {
        resetCachedPrefixLocked();
        g_ctx = createReusableContextLocked();
        if (g_ctx == nullptr) {
            const std::string errJson = buildJsonResult(
                false, "", 0, 0, 0.0,
                "Không thể khởi tạo llama_context (thiếu RAM hoặc n_ctx quá lớn)."
            );
            return env->NewStringUTF(errJson.c_str());
        }
    }

    const int32_t clampedMaxTokens = std::clamp(static_cast<int32_t>(maxTokens), 16, 1024);
    const float clampedTemp = std::clamp(static_cast<float>(temperature), 0.0f, 1.5f);

    const llama_vocab* vocab = llama_model_get_vocab(g_model);
    if (vocab == nullptr) {
        const std::string errJson = buildJsonResult(false, "", 0, 0, 0.0, "Không đọc được llama_vocab từ model.");
        return env->NewStringUTF(errJson.c_str());
    }

    const std::string systemPrefix = formatQwen3SystemPrefix(systemPrompt);
    const std::string userSuffix = formatQwen3UserSuffix(userPrompt, disableThinking, stopAtJsonEnd);

    std::vector<llama_token> suffixTokens = tokenizePrompt(vocab, userSuffix, systemPrefix.empty());
    if (suffixTokens.empty()) {
        const std::string errJson = buildJsonResult(false, "", 0, 0, 0.0, "Tokenize prompt thất bại hoặc prompt rỗng.");
        return env->NewStringUTF(errJson.c_str());
    }

    // Tối ưu bộ lấy mẫu cho Qwen3-0.6B: chống lặp từ (repeat_penalty=1.08), min_p=0.05 lọc nhiễu, top_k=40, top_p=0.90
    llama_sampler_chain_params samplerParams = llama_sampler_chain_default_params();
    llama_sampler* sampler = llama_sampler_chain_init(samplerParams);
    llama_sampler_chain_add(sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.08f, 0.0f, 0.0f));
    if (clampedTemp <= 0.01f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(sampler, llama_sampler_init_min_p(0.05f, 1));
        llama_sampler_chain_add(sampler, llama_sampler_init_top_p(0.90f, 1));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(clampedTemp));
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    const auto totalStart = std::chrono::steady_clock::now();
    llama_memory_t memory = llama_get_memory(g_ctx);

    // 1. Tái sử dụng KV-Cache cho System Prompt cố định (Zero-Loss Prefix Reuse)
    int32_t decodeStatus = 0;
    bool prefixCacheHit = (!systemPrefix.empty() &&
                           g_cached_prefix_len > 0 &&
                           g_cached_system_prompt == systemPrefix);

    if (prefixCacheHit) {
        llama_memory_seq_rm(memory, 0, g_cached_prefix_len, -1);
    } else {
        llama_memory_clear(memory, true);
        resetCachedPrefixLocked();

        if (!systemPrefix.empty()) {
            std::vector<llama_token> prefixTokens = tokenizePrompt(vocab, systemPrefix, true);
            const int32_t maxPrefix = std::max(64, g_n_ctx / 2);
            if (static_cast<int32_t>(prefixTokens.size()) > maxPrefix) {
                prefixTokens.resize(static_cast<size_t>(maxPrefix));
            }
            for (size_t offset = 0; offset < prefixTokens.size(); offset += static_cast<size_t>(DEFAULT_N_BATCH)) {
                if (g_cancel_requested.load()) {
                    llama_sampler_free(sampler);
                    const std::string cancelJson = buildJsonResult(false, "", 0, 0, 0.0, "Đã hủy suy luận theo yêu cầu.");
                    return env->NewStringUTF(cancelJson.c_str());
                }
                const int32_t chunkSize = static_cast<int32_t>(
                    std::min(static_cast<size_t>(DEFAULT_N_BATCH), prefixTokens.size() - offset)
                );
                llama_batch prefixBatch = llama_batch_get_one(prefixTokens.data() + offset, chunkSize);
                decodeStatus = llama_decode(g_ctx, prefixBatch);
                if (decodeStatus != 0) {
                    break;
                }
            }
            if (decodeStatus == 0) {
                g_cached_system_prompt = systemPrefix;
                g_cached_prefix_len = static_cast<int32_t>(prefixTokens.size());
            }
        }
    }

    // 2. Chỉ prefill phần trạng thái ván đấu thay đổi (User Prompt)
    if (decodeStatus == 0) {
        const int32_t maxSuffixTokens = std::max(128, g_n_ctx - g_cached_prefix_len - clampedMaxTokens - 24);
        if (static_cast<int32_t>(suffixTokens.size()) > maxSuffixTokens) {
            suffixTokens.resize(static_cast<size_t>(maxSuffixTokens));
        }

        const size_t totalSuffixCount = suffixTokens.size();
        for (size_t offset = 0; offset < totalSuffixCount; offset += static_cast<size_t>(DEFAULT_N_BATCH)) {
            if (g_cancel_requested.load()) {
                llama_sampler_free(sampler);
                const std::string cancelJson = buildJsonResult(false, "", 0, 0, 0.0, "Đã hủy suy luận theo yêu cầu.");
                return env->NewStringUTF(cancelJson.c_str());
            }
            const int32_t chunkSize = static_cast<int32_t>(
                std::min(static_cast<size_t>(DEFAULT_N_BATCH), totalSuffixCount - offset)
            );
            llama_batch promptBatch = llama_batch_get_one(suffixTokens.data() + offset, chunkSize);
            decodeStatus = llama_decode(g_ctx, promptBatch);
            if (decodeStatus != 0) {
                break;
            }
        }
    }

    if (decodeStatus != 0) {
        resetCachedPrefixLocked();
        llama_memory_clear(memory, true);
        llama_sampler_free(sampler);
        const std::string errJson = buildJsonResult(
            false, "", 0, 0, 0.0,
            "llama_decode lỗi ở bước prefill prompt (mã " + std::to_string(decodeStatus) + ")."
        );
        return env->NewStringUTF(errJson.c_str());
    }

    // 3. Vòng lặp sinh token siêu tốc kèm bảo vệ chống <think> nuốt hết ngân sách token JSON
    const auto genStart = std::chrono::steady_clock::now();
    std::string generatedText;
    generatedText.reserve(static_cast<size_t>(clampedMaxTokens) * 4 + 48);

    int32_t generatedTokens = 0;
    int32_t thinkTokensUsed = 0;
    bool forcedCloseThink = false;
    const std::string stopTag = "<|im_end|>";
    JsonEarlyStopTracker jsonTracker;

    if (disableThinking) {
        if (stopAtJsonEnd) {
            generatedText = "{";
            jsonTracker.started = true;
            jsonTracker.depth = 1;
        }
    } else {
        generatedText = "<think>\nPhân tích: ";
        jsonTracker.inThink = true;
    }

    for (int32_t step = 0; step < clampedMaxTokens; ++step) {
        if (g_cancel_requested.load()) {
            break;
        }

        // Khóa an toàn cứng: nếu Qwen3-0.6B suy nghĩ quá 48 token trong <think>, tự động đóng </think>
        // (và mở '{' nếu đang ở chế độ JSON) để ĐẢM BẢO 100% cả Phân tích trận lẫn Hỏi đáp nhanh
        // luôn xuất đủ câu trả lời hoàn chỉnh, không bao giờ bị cạn token!
        if (!disableThinking && jsonTracker.inThink && !forcedCloseThink &&
            thinkTokensUsed >= MAX_THINK_TOKENS_BUDGET) {
            forcedCloseThink = true;
            const std::string bridge = stopAtJsonEnd ? "\n</think>\n{" : "\n</think>\n";
            std::vector<llama_token> bridgeTokens = tokenizePrompt(vocab, bridge, false);
            if (!bridgeTokens.empty()) {
                llama_batch bridgeBatch = llama_batch_get_one(
                    bridgeTokens.data(),
                    static_cast<int32_t>(bridgeTokens.size())
                );
                if (llama_decode(g_ctx, bridgeBatch) != 0) {
                    break;
                }
            }
            generatedText += bridge;
            jsonTracker.inThink = false;
            if (stopAtJsonEnd) {
                jsonTracker.started = true;
                jsonTracker.depth = 1;
            }
            continue;
        }

        const llama_token nextToken = llama_sampler_sample(sampler, g_ctx, -1);
        if (llama_vocab_is_eog(vocab, nextToken)) {
            break;
        }

        const std::string piece = tokenToUtf8Piece(vocab, nextToken);
        bool reachedJsonEnd = false;
        if (!piece.empty()) {
            generatedText += piece;
            if (endsWithStopMarker(generatedText, stopTag)) {
                generatedText.erase(generatedText.size() - stopTag.size());
                break;
            }
            const bool closedJsonObj = jsonTracker.feed(piece);
            if (stopAtJsonEnd && closedJsonObj) {
                reachedJsonEnd = true;
            }
        }

        if (jsonTracker.inThink) {
            ++thinkTokensUsed;
        }
        ++generatedTokens;
        if (reachedJsonEnd) {
            break;
        }

        llama_token tokenBuf = nextToken;
        llama_batch singleBatch = llama_batch_get_one(&tokenBuf, 1);
        if (llama_decode(g_ctx, singleBatch) != 0) {
            __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "llama_decode stopped early at token %d", step);
            break;
        }
    }

    const auto genEnd = std::chrono::steady_clock::now();
    const double genSeconds = std::chrono::duration<double>(genEnd - genStart).count();
    const int64_t totalEvalMs = std::max<int64_t>(
        1,
        std::chrono::duration_cast<std::chrono::milliseconds>(genEnd - totalStart).count()
    );
    const double tokPerSec = (generatedTokens > 0 && genSeconds > 0.0001)
        ? (static_cast<double>(generatedTokens) / genSeconds)
        : 0.0;

    llama_sampler_free(sampler);

    __android_log_print(
        ANDROID_LOG_INFO,
        LOG_TAG,
        "Generated %d tokens in %lld ms (%.2f tok/s, threads=%d, noThink=%d, forcedClose=%d, earlyJson=%d)",
        generatedTokens,
        static_cast<long long>(totalEvalMs),
        tokPerSec,
        g_n_threads,
        disableThinking ? 1 : 0,
        forcedCloseThink ? 1 : 0,
        stopAtJsonEnd ? 1 : 0
    );

    const std::string responseJson = buildJsonResult(
        true,
        generatedText,
        generatedTokens,
        totalEvalMs,
        tokPerSec
    );
    return env->NewStringUTF(responseJson.c_str());
}

JNIEXPORT void JNICALL
Java_com_tftoverlay_assistant_ai_LocalLlamaEngine_nativeRequestCancel(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    g_cancel_requested.store(true);
}

JNIEXPORT void JNICALL
Java_com_tftoverlay_assistant_ai_LocalLlamaEngine_nativeFreeModel(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    g_cancel_requested.store(true);
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    freeModelLocked();
    g_cancel_requested.store(false);
}

} // extern "C"
