package com.musick.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Native lyrics translator supporting DeepL (Free ":fx" / Pro) and OpenAI-compatible LLMs
 * (OpenRouter, OpenAI, Anthropic, Gemini, Mistral, xAI, Perplexity, Inception Labs, Custom).
 */
public final class LyricsTranslator {
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final String DEFAULT_OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions";

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build();

    private LyricsTranslator() {}

    public static String translate(
            String provider,
            String text,
            String targetLanguage,
            String apiKey,
            String baseUrl,
            String model,
            String formality,
            String customSystemPrompt,
            int maxRetries
    ) throws Exception {
        if (text == null || text.trim().isEmpty()) {
            throw new IllegalArgumentException("Input text is empty");
        }
        String p = provider == null ? "" : provider.trim();
        if ("DeepL".equalsIgnoreCase(p)) {
            return translateWithDeepL(text, targetLanguage, apiKey, formality, Math.max(1, maxRetries));
        }
        String resolvedUrl = resolveProviderUrl(p, baseUrl);
        return translateWithLlm(text, targetLanguage, apiKey, resolvedUrl, model, customSystemPrompt, Math.max(1, maxRetries));
    }

    private static String resolveProviderUrl(String provider, String baseUrl) {
        if (baseUrl != null && !baseUrl.trim().isEmpty()) {
            return baseUrl.trim();
        }
        switch (provider.toLowerCase(Locale.ROOT)) {
            case "openai":
                return "https://api.openai.com/v1/chat/completions";
            case "anthropic":
                return "https://api.anthropic.com/v1/messages";
            case "gemini":
                return "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
            case "mistral":
                return "https://api.mistral.ai/v1/chat/completions";
            case "xai":
                return "https://api.x.ai/v1/chat/completions";
            case "perplexity":
                return "https://api.perplexity.ai/chat/completions";
            case "inception":
            case "inception labs":
                return "https://api.inceptionlabs.ai/v1/chat/completions";
            case "openrouter":
            default:
                return DEFAULT_OPENROUTER_URL;
        }
    }

    private static String mapDeepLLanguage(String targetLanguage) {
        if (targetLanguage == null || targetLanguage.trim().isEmpty()) return "EN-US";
        String lower = targetLanguage.trim().toLowerCase(Locale.ROOT);
        switch (lower) {
            case "zh":
            case "zh-cn":
            case "zh-tw":
            case "zh-hans":
            case "zh-hant":
                return "ZH";
            case "pt":
            case "pt-pt":
                return "PT-PT";
            case "pt-br":
                return "PT-BR";
            case "en":
            case "en-us":
                return "EN-US";
            case "en-gb":
                return "EN-GB";
            default:
                String upper = targetLanguage.trim().toUpperCase(Locale.ROOT);
                return upper.length() >= 2 ? upper.substring(0, 2) : upper;
        }
    }

    private static String translateWithDeepL(
            String text,
            String targetLanguage,
            String apiKey,
            String formality,
            int maxRetries
    ) throws Exception {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new IllegalArgumentException("DeepL API key is required");
        }
        String trimmedKey = apiKey.trim();
        String endpoint = trimmedKey.endsWith(":fx")
                ? "https://api-free.deepl.com/v2/translate"
                : "https://api.deepl.com/v2/translate";

        String[] lines = text.split("\\r?\\n", -1);
        JSONArray textArr = new JSONArray();
        for (String line : lines) {
            textArr.put(line);
        }

        JSONObject payload = new JSONObject();
        payload.put("text", textArr);
        payload.put("target_lang", mapDeepLLanguage(targetLanguage));
        if (formality != null && !formality.trim().isEmpty() && !"default".equalsIgnoreCase(formality.trim())) {
            payload.put("formality", formality.trim());
        }
        payload.put("preserve_formatting", true);

        Exception lastError = null;
        for (int attempt = 0; attempt < maxRetries; attempt++) {
            try {
                Request req = new Request.Builder()
                        .url(endpoint)
                        .addHeader("Authorization", "DeepL-Auth-Key " + trimmedKey)
                        .addHeader("Content-Type", "application/json")
                        .post(RequestBody.create(payload.toString(), JSON_MEDIA_TYPE))
                        .build();
                try (Response res = CLIENT.newCall(req).execute()) {
                    ResponseBody body = res.body();
                    String bodyStr = body != null ? body.string() : "";
                    if (!res.isSuccessful()) {
                        Exception err = new Exception("DeepL HTTP " + res.code() + ": " + bodyStr);
                        if (res.code() < 500 && res.code() != 429) throw err;
                        lastError = err;
                    } else {
                        JSONObject json = new JSONObject(bodyStr);
                        JSONArray translations = json.optJSONArray("translations");
                        if (translations == null || translations.length() == 0) {
                            throw new Exception("No translation received from DeepL");
                        }
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < translations.length(); i++) {
                            if (i > 0) sb.append('\n');
                            sb.append(translations.getJSONObject(i).optString("text", ""));
                        }
                        return sb.toString();
                    }
                }
            } catch (Exception e) {
                lastError = e;
            }
            if (attempt + 1 < maxRetries) {
                Thread.sleep(1000L * (attempt + 1));
            }
        }
        throw lastError != null ? lastError : new Exception("DeepL translation failed");
    }

    private static String translateWithLlm(
            String text,
            String targetLanguage,
            String apiKey,
            String url,
            String model,
            String customSystemPrompt,
            int maxRetries
    ) throws Exception {
        String sysPrompt = (customSystemPrompt != null && !customSystemPrompt.trim().isEmpty())
                ? customSystemPrompt.trim()
                : "You are a precise song lyrics translator. Translate each line into " + targetLanguage
                        + " preserving line breaks and emotional nuance. Return only the translated lines.";

        boolean isAnthropic = url.contains("anthropic.com");
        JSONObject payload = new JSONObject();
        payload.put("model", (model != null && !model.trim().isEmpty()) ? model.trim() : "openai/gpt-4o-mini");

        if (isAnthropic) {
            payload.put("max_tokens", 4096);
            payload.put("system", sysPrompt);
            JSONArray msgs = new JSONArray();
            msgs.put(new JSONObject().put("role", "user").put("content", text));
            payload.put("messages", msgs);
        } else {
            JSONArray msgs = new JSONArray();
            msgs.put(new JSONObject().put("role", "system").put("content", sysPrompt));
            msgs.put(new JSONObject().put("role", "user").put("content", text));
            payload.put("messages", msgs);
            payload.put("temperature", 0.3);
        }

        Exception lastError = null;
        for (int attempt = 0; attempt < maxRetries; attempt++) {
            try {
                Request.Builder reqBuilder = new Request.Builder()
                        .url(url)
                        .addHeader("Content-Type", "application/json")
                        .addHeader("X-Title", "Musick");

                if (apiKey != null && !apiKey.trim().isEmpty()) {
                    if (isAnthropic) {
                        reqBuilder.addHeader("x-api-key", apiKey.trim());
                        reqBuilder.addHeader("anthropic-version", "2023-06-01");
                    } else {
                        reqBuilder.addHeader("Authorization", "Bearer " + apiKey.trim());
                    }
                }
                reqBuilder.post(RequestBody.create(payload.toString(), JSON_MEDIA_TYPE));

                try (Response res = CLIENT.newCall(reqBuilder.build()).execute()) {
                    ResponseBody body = res.body();
                    String bodyStr = body != null ? body.string() : "";
                    if (!res.isSuccessful()) {
                        Exception err = new Exception("Translation failed: HTTP " + res.code() + " " + bodyStr);
                        if (res.code() < 500) throw err;
                        lastError = err;
                    } else {
                        JSONObject json = new JSONObject(bodyStr);
                        if (isAnthropic) {
                            JSONArray content = json.optJSONArray("content");
                            if (content != null && content.length() > 0) {
                                return content.getJSONObject(0).optString("text", "").trim();
                            }
                        } else {
                            JSONArray choices = json.optJSONArray("choices");
                            if (choices != null && choices.length() > 0) {
                                JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
                                if (msg != null) {
                                    return msg.optString("content", "").trim();
                                }
                            }
                        }
                        throw new Exception("No translation received");
                    }
                }
            } catch (Exception e) {
                lastError = e;
            }
            if (attempt + 1 < maxRetries) {
                Thread.sleep(1000L * (attempt + 1));
            }
        }
        throw lastError != null ? lastError : new Exception("LLM translation failed");
    }
}
