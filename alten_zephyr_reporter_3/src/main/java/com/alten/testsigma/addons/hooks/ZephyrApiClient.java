package com.alten.testsigma.addons.hooks;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.*;

import java.io.IOException;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

public class ZephyrApiClient {
    private final String projectKey;
    private final String cycleKey;
    private final ObjectMapper objectMapper;
    private Map<String, String> zephyrNameKeyMap;

    public ZephyrApiClient(String projectKey, String cycleKey, ObjectMapper objectMapper) {
        this.projectKey   = projectKey;
        this.cycleKey     = cycleKey;
        this.objectMapper = objectMapper;
    }
    public Map<String, String> extractNameKeyMap(String apiToken) {
        int startAt          = 0;
        final int maxResults = 1000;
        boolean isLast       = false;

        Map<String, String> nameKeyMap = new HashMap<>();
        OkHttpClient client = new OkHttpClient();
        ObjectMapper mapper = new ObjectMapper();

        try {
            while (!isLast) {
                HttpUrl url = HttpUrl.parse("https://api.zephyrscale.smartbear.com/v2/testcases")
                        .newBuilder()
                        .addQueryParameter("projectKey", projectKey)
                        .addQueryParameter("startAt",    String.valueOf(startAt))
                        .addQueryParameter("maxResults", String.valueOf(maxResults))
                        .build();

                Request request = new Request.Builder()
                        .url(url)
                        .get()
                        .addHeader("Authorization", "Bearer " + apiToken)
                        .addHeader("Accept",        "application/json")
                        .build();

                try (Response response = client.newCall(request).execute()) {
                    if (!response.isSuccessful()) {
                        throw new IOException("HTTP " + response.code() + ": " + response.message());
                    }
                    String corpo = response.body().string();

                    JsonNode root    = mapper.readTree(corpo);
                    ArrayNode values = (ArrayNode) root.path("values");
                    for (JsonNode tc : values) {
                        String name = tc.path("name").asText(null);
                        String key  = tc.path("key").asText(null);
                        String k    = ZephyrLogUtils.normalizeKey(name);

                        if (key  != null
                                && name != null
                                && !name.trim().isEmpty()
                                && !k.isEmpty()) {
                            nameKeyMap.put(k, key);
                        }
                    }

                    isLast  = root.path("isLast").asBoolean(false);
                    startAt += maxResults;
                }
            }
        } catch (Exception e) {
            ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                    "eccezione in extractNameKeyMap",
                    e.toString(),
                    null,
                    null);
        }
        return nameKeyMap;
    }
    public String sendTestExecution(TestsigmaApiClient.TestCaseInfo info, JsonNode tcNode, String zephyrApiKey) throws IOException {
        if (tcNode == null) {
            return null;
        }
        String rawFull  = tcNode.path("testCaseName").asText();
        String fullName = ZephyrLogUtils.normalizeKey(rawFull);
        String rawResult = tcNode.path("result").asText();
        String status;
        switch (rawResult) {
            case "SUCCESS": status = "Pass";         break;
            case "FAILURE": status = "Fail";         break;
            default:
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                    "ZephyrApiClient – skip Not Executed",
                    "Test in stato intermedio, verrà pushato nella re-run",
                    "testCaseName=" + rawFull, null);
                return null;
        }

        Map<String, String> nameKeyMap = this.zephyrNameKeyMap != null
                ? this.zephyrNameKeyMap
                : extractNameKeyMap(zephyrApiKey);

        String testCaseKey = null;
        if (fullName.contains("_")) {
            String shortName = fullName.substring(fullName.indexOf("_") + 1);
            for (Map.Entry<String, String> e : nameKeyMap.entrySet()) {
                if (shortName.equals(e.getKey())) {
                    testCaseKey = e.getValue();
                    break;
                }
            }
        }
        if (testCaseKey == null) {
            for (Map.Entry<String, String> e : nameKeyMap.entrySet()) {
                if (fullName.equals(e.getKey())) {
                    testCaseKey = e.getValue();
                    break;
                }
            }
        }
        if (testCaseKey == null) {
            ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                    "ZephyrReporter – skip",
                    "Chiave non trovata per " + fullName,
                    null, null);
            return null;
        }

        long executionTime = Duration.between(info.startTime, info.endTime).toMillis();
        if (executionTime == 0) {
            executionTime = Duration.ofMinutes(2).toMillis();
        }

        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");
        ZonedDateTime localZdt = info.endTime.atZone(ZoneId.of("Europe/Rome"));
        ZonedDateTime utcZdt   = localZdt.withZoneSameInstant(ZoneOffset.UTC);
        String actualEndDate   = utcZdt.format(fmt);

        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                "parseTestCaseResults – actualEndDate",
                "Valore formattato di endTime dopo conversione",
                actualEndDate,
                Map.of("rawLocalTime", info.endTime.toString()));

        ObjectNode payloadNode = objectMapper.createObjectNode()
                .put("projectKey",    projectKey)
                .put("testCycleKey",  cycleKey)
                .put("testCaseKey",   testCaseKey)
                .put("statusName",    status)
                .put("actualEndDate", actualEndDate)
                .put("executionTime", executionTime);

        String payload = objectMapper.writeValueAsString(payloadNode);

        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                "REQUEST_ZEPHYR", "JSON inviato a Zephyr", payload, null);

        OkHttpClient client = new OkHttpClient().newBuilder()
                .addInterceptor(new RateLimitInterceptor(3, 1000L))
                .build();

        MediaType mediaType = MediaType.parse("application/json");
        RequestBody body    = RequestBody.create(mediaType, payload);
        Request request     = new Request.Builder()
                .url("https://api.zephyrscale.smartbear.com/v2/testexecutions")
                .method("POST", body)
                .addHeader("Content-Type",  "application/json")
                .addHeader("Authorization", "Bearer " + zephyrApiKey)
                .build();

        try (Response response = client.newCall(request).execute()) {
            String responseBody = response.body().string();
            if (!response.isSuccessful()) {
                ZephyrLogUtils.logError(
                        "ZephyrReporter – HTTP error",
                        "Ricevuto codice " + response.code(),
                        payload,
                        new IOException("HTTP " + response.code() + ": " + response.message()),
                        Map.of("requestUrl", "https://api.zephyrscale.smartbear.com/v2/testexecutions"));
                throw new IOException("Unexpected code " + response.code() + ": " + response.message());
            }
            ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                    "ZephyrReporter – success",
                    "TestExecution inviata correttamente",
                    responseBody,
                    Map.of("testCaseKey", testCaseKey, "status", status));
            return responseBody;
        } catch (Exception e) {
            ZephyrLogUtils.logError(
                    "ZephyrReporter – exception during POST",
                    "Fallimento nell'invio della request a Zephyr",
                    payload,
                    e,
                    Map.of("testCaseKey", testCaseKey, "status", status));
            throw e;
        }
    }
    public void setZephyrNameKeyMap(Map<String, String> map) {
        this.zephyrNameKeyMap = map;
    }

    public Map<String, String> getZephyrNameKeyMap() {
        return zephyrNameKeyMap;
    }
}
