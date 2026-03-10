package com.alten.testsigma.addons.hooks;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.testsigma.sdk.RunResult;
import com.testsigma.sdk.TestCaseResult;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

public class TestsigmaApiClient {
    private final RunResult runResult;
    private final Map<String, String> zephyrNameKeyMap;

    public TestsigmaApiClient(RunResult runResult, Map<String, String> zephyrNameKeyMap) {
        this.runResult = runResult;
        this.zephyrNameKeyMap = zephyrNameKeyMap;
    }
    //inners
    public static class TestCaseInfo {
        public final long resultId;
        public final LocalDateTime startTime;
        public final LocalDateTime endTime;
        public final String testCaseKey;

        public TestCaseInfo(long resultId, LocalDateTime startTime, LocalDateTime endTime, String testCaseKey) {
            this.resultId    = resultId;
            this.startTime   = startTime;
            this.endTime     = endTime;
            this.testCaseKey = testCaseKey;
        }
    }
    public static class ParentRunInfo {
        public final long firstRunId;
        public final String executionName;

        public ParentRunInfo(long firstRunId, String executionName) {
            this.firstRunId    = firstRunId;
            this.executionName = executionName;
        }
    }

    public ParentRunInfo getParentRun(String apiToken) throws IOException {
        long firstRunId = 0;
        String executionName = null;
        ObjectMapper mapper = new ObjectMapper();
        OkHttpClient client = new OkHttpClient().newBuilder().build();
        Request request = new Request.Builder()
                .url("https://app.testsigma.com/api/v1/execution_results/" + runResult.getId())
                .get()
                .addHeader("Authorization", "Bearer " + apiToken)
                .addHeader("Accept", "application/json")
                .build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("Unexpected code " + response);
            }
            String jsonBody = response.body().string();
            JsonNode root = mapper.readTree(jsonBody);
            firstRunId = root.path("execution").path("lastRunId").asInt(-1);
            executionName = root.path("execution").path("name").asText(null);
            if (executionName == null || executionName.isBlank()) {
                executionName = root.path("name").asText(null);
            }
        }
        return new ParentRunInfo(firstRunId, executionName);
    }

    public List<JsonNode> fetchAllTestCasesJson(String apiToken, String executionId) throws IOException {
        OkHttpClient client = new OkHttpClient();
        Request request = new Request.Builder()
                .url("https://app.testsigma.com/api/v1/execution_results/"
                        + executionId + "/test_case_results")
                .get()
                .addHeader("Authorization", "Bearer " + apiToken)
                .addHeader("Accept", "application/json")
                .build();

        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("Unexpected code " + response);
            }
            String jsonBody = response.body().string();
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(jsonBody);
            ArrayNode array = (ArrayNode) root.path("testCases");
            List<JsonNode> list = new ArrayList<>();
            array.forEach(list::add);
            return list;
        }
    }

    public List<TestCaseInfo> buildTestCaseInfos(List<JsonNode> allNodes) {
        Map<Long, TestCaseResult> sdkById = runResult.getMachineResults().stream()
                .flatMap(m -> m.getSuiteResults().stream())
                .flatMap(s -> s.getCaseResults().stream())
                .collect(Collectors.toMap(
                        c -> Long.parseLong(c.getId().toString()),
                        Function.identity()
                ));

        List<TestCaseInfo> infos = new ArrayList<>();
        for (JsonNode node : allNodes) {
            long rid = node.path("testCaseResultId").asLong();
            TestCaseResult sdkResult = sdkById.get(rid);
            String displayName = node.path("name").asText(null);
            if (displayName == null || displayName.isBlank()) {
                displayName = node.path("testCaseName").asText(null);
            }
            if (displayName == null || displayName.isBlank()) {
                displayName = "res#" + rid;
            }
            String testCaseKey = displayName;
            if (zephyrNameKeyMap != null) {
                String norm = ZephyrLogUtils.normalizeKey(displayName);
                testCaseKey = zephyrNameKeyMap.getOrDefault(norm, displayName);
            }
            if (sdkResult == null) {
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "buildTestCaseInfos – fallback",
                        "Nessun timing SDK, uso default per resultId",
                        "resultId=" + rid,
                        null);
                LocalDateTime end = runResult.getEndTime().toLocalDateTime();
                infos.add(new TestCaseInfo(rid, end, end, testCaseKey));
                continue;
            }
            LocalDateTime start = sdkResult.getStartTime().toLocalDateTime();
            LocalDateTime end   = sdkResult.getEndTime().toLocalDateTime();
            infos.add(new TestCaseInfo(rid, start, end, testCaseKey));
        }
        return infos;
    }

    public Map<String, String> fetchDeviceAndAppInfo2(String apiToken) {
        Map<String, String> result = new HashMap<>();
        result.put("title", "Unknown device");
        result.put("osVersion", "Unknown OS");
        result.put("applicationType", "Unknown");
        result.put("app", "");
        result.put("browserVersion", "");

        OkHttpClient client = new OkHttpClient();
        ObjectMapper mapper = new ObjectMapper();
        String executionId = runResult.getReRunParentId() != null
                ? runResult.getReRunParentId().toString()
                : runResult.getId().toString();

        Request request = new Request.Builder()
                .url("https://app.testsigma.com/api/v2/test_runs/" + executionId + "/test_device_results")
                .get()
                .addHeader("Authorization", "Bearer " + apiToken)
                .addHeader("Accept", "application/json")
                .build();

        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "fetchDeviceAndAppInfo: chiamata fallita HTTP={}",
                        "",
                        String.valueOf(response.code()),
                        null);
                return result;
            }

            JsonNode root = mapper.readTree(response.body().string());
            ArrayNode content = (ArrayNode) root.path("content");

            if (content == null || content.isEmpty()) {
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "fetchDeviceAndAppInfo: content vuoto per executionId={}",
                        "",
                        executionId,
                        null);
                return result;
            }

            JsonNode deviceResult = content.get(0);
            JsonNode deviceConfig = deviceResult.path("deviceConfiguration");
            result.put("title", deviceConfig.path("title").asText("Unknown device"));
            result.put("osVersion", deviceConfig.path("osVersion").asText(""));

            String applicationType = deviceResult.path("applicationType").asText("");
            result.put("applicationType", applicationType);

            if ("WebApplication".equalsIgnoreCase(applicationType)) {
                String browserVersion = deviceConfig.path("browserVersion").asText("");
                result.put("browserVersion", browserVersion);
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "Device WEB rilevato, browserVersion={}", "", browserVersion, null);
            } else {
                JsonNode appDetails = deviceResult.path("appDetails");
                String app = appDetails.path("app").asText("");
                result.put("app", app);
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "Device MOBILE rilevato, app={}", "", app, null);
            }

        } catch (Exception e) {
            ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                    "fetchDeviceAndAppInfo: errore inatteso, uso fallback",
                    "",
                    String.valueOf(e),
                    null);
        }

        return result;
    }
}