package com.alten.testsigma.addons.hooks;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.testsigma.sdk.Hook;
import com.testsigma.sdk.HookType;
import com.testsigma.sdk.Result;
import com.testsigma.sdk.annotation.RunResult;
import com.testsigma.sdk.annotation.TestData;
import com.testsigma.sdk.annotation.TestPlanHook;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@TestPlanHook(name = "ALTEN Zephyr report uplader 2.0", type = HookType.AFTER)
public class ZephyrReporter2 extends Hook {

    @TestData(reference = "{TESTSIGMA_API_KEY}")
    private com.testsigma.sdk.TestData testsigmaToken;
    @TestData(reference = "{ZEPHYR_API_KEY}")
    private com.testsigma.sdk.TestData zephyrApiToken;
    @TestData(reference = "{ZEPHYR_CYCLE_ID}")
    private com.testsigma.sdk.TestData cycleId;
    @TestData(reference = "{ZEPHYR_PROJECT_NAME}")
    private static com.testsigma.sdk.TestData projectName;
    @TestData(reference = "{DISCORD_WEBHOOK_URL}")
    private com.testsigma.sdk.TestData discordWebhookUrl;
    @TestData(reference = "{DISCORD_NOTIFICATION}")
    private com.testsigma.sdk.TestData discordNotification;
    @TestData(reference = "{AUTO_RERUN_ENABLED}")
    private com.testsigma.sdk.TestData autoReRunEnabled;
    @RunResult
    private static com.testsigma.sdk.RunResult runResult;
    private final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private Map<String, String> zephyrNameKeyMap = null;
    @Override
    protected Result execute() {

        // --- Rotazione log
        Path logPath = Paths.get(ZephyrLogUtils.FILE_LOG);
        long maxSize = 5L * 1024 * 1024;
        int maxLines = 1000;
        if (Files.exists(logPath)) {
            try {
                long size = Files.size(logPath);
                if (size > maxSize) {
                    List<String> lines = Files.readAllLines(logPath);
                    int start = Math.max(0, lines.size() - maxLines);
                    Files.write(logPath, lines.subList(start, lines.size()));
                    ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                            "Log rotation",
                            "File >5MB, troncate a ultime " + maxLines + " righe",
                            "Original size=" + size + " bytes", null);
                }
            } catch (IOException ioe) {
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "Log rotation error", "Errore nel troncare il log", ioe.getMessage(), null);
            }
        }

        // --- Validazione parametri
        Object rawVal = discordNotification.getValue();
        if (rawVal == null) {
            setErrorMessage("Variabile DISCORD_NOTIFICATION non impostata, inserire on/off");
            return Result.FAILED;
        }
        boolean notifyDiscord = "on".equalsIgnoreCase(rawVal.toString());
        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                "DEBUG DiscordNotification", "rawVal = '" + rawVal + "'",
                "notifyDiscord = " + notifyDiscord, null);
        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                "DEBUG Webhook URL", "discordWebhookUrl = " + discordWebhookUrl.getValue(), null, null);

        Object rawAutoReRun = autoReRunEnabled.getValue();
        if (rawAutoReRun == null) {
            setErrorMessage("Variabile AUTO_RERUN_ENABLED non impostata, inserire true/false");
            return Result.FAILED;
        }
        boolean isAutoReRunEnabled = Boolean.parseBoolean(rawAutoReRun.toString());
        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                "DEBUG AUTO_RERUN_ENABLED", "rawAutoReRun = '" + rawAutoReRun + "'",
                "isAutoReRunEnabled = " + isAutoReRunEnabled, null);

        boolean allSuccess = true;
        String error = "";

        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG, "INIZIO ESECUZIONE TESTSIGMA HOOK", "", "", null);

        // --- Inizializzazione client
        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                "DEBUG", "Inizializzazione zephyrNameKeyMap", null, null);
        ZephyrApiClient tempClient = new ZephyrApiClient(
                projectName.getValue().toString(),
                cycleId.getValue().toString(),
                OBJECT_MAPPER);
        zephyrNameKeyMap = tempClient.extractNameKeyMap(zephyrApiToken.getValue().toString());
        TestsigmaApiClient tsClient = new TestsigmaApiClient(runResult, zephyrNameKeyMap);
        ZephyrApiClient zephyrClient = new ZephyrApiClient(
                projectName.getValue().toString(),
                cycleId.getValue().toString(),
                OBJECT_MAPPER);
        zephyrClient.setZephyrNameKeyMap(zephyrNameKeyMap);
        DiscordNotifier discordNotifier = new DiscordNotifier(
                runResult,
                discordWebhookUrl.getValue().toString(),
                tsClient,
                OBJECT_MAPPER);

        // --- getParentRun
        long rootRun;
        String runName = "Test Execution Report";
        try {
            TestsigmaApiClient.ParentRunInfo parent = tsClient.getParentRun(
                    testsigmaToken.getValue().toString());
            rootRun = parent.firstRunId;
            runName = (parent.executionName != null && !parent.executionName.isBlank())
                    ? parent.executionName : runName;
            ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                    "getParentRun", "id=" + rootRun + " name=" + runName, null, null);
        } catch (IOException e) {
            ZephyrLogUtils.logError(
                    "execute – getParentRun failed",
                    "Impossibile recuperare l'execution parent da TestSigma",
                    "runResultId=" + runResult.getId(), e,
                    Map.of("testsigmaApiKey", "<hidden>"));
            setErrorMessage("Errore critico nel getParentRun: impossibile proseguire");
            return Result.FAILED;
        }

        // --- Recupero test cases
        long currentID   = Long.parseLong(runResult.getId().toString());
        Long rerunParent = runResult.getReRunParentId();
        boolean isReRun  = (rerunParent != null);
        String execToUse = String.valueOf(currentID);
        String cycleKey  = cycleId.getValue().toString();
        Path summaryFile = ZephyrLogUtils.getDownloadDirectory()
                .resolve("logs").resolve("summary_" + cycleKey + ".json");

        List<JsonNode> allTestCases;
        try {
            allTestCases = tsClient.fetchAllTestCasesJson(
                    testsigmaToken.getValue().toString(), execToUse);
        } catch (IOException e) {
            throw new RuntimeException("fetchAllTestCasesJson fallita", e);
        }

        List<TestsigmaApiClient.TestCaseInfo> infos;
        infos = tsClient.buildTestCaseInfos(allTestCases);

        Map<Long, JsonNode> nodeById = allTestCases.stream()
                .collect(Collectors.toMap(
                        tc -> tc.path("testCaseResultId").asLong(),
                        Function.identity()
                ));

        // --- Invio a Zephyr
        Map<String, TestsigmaApiClient.TestCaseInfo> latestPerCase = new HashMap<>();
        for (TestsigmaApiClient.TestCaseInfo info : infos) {
            JsonNode tcNode = nodeById.get(info.resultId);
            try {
                if (tcNode == null) {
                    ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                            "execute – skip", "Nessun JSON per resultId",
                            "resultId=" + info.resultId, null);
                    continue;
                }
                String key = (info.testCaseKey != null && !info.testCaseKey.isBlank())
                        ? info.testCaseKey : ("res#" + info.resultId);
                TestsigmaApiClient.TestCaseInfo prev = latestPerCase.get(key);
                if (prev == null || info.endTime.isAfter(prev.endTime)) {
                    latestPerCase.put(key, info);
                }
                String response = zephyrClient.sendTestExecution(
                        info, tcNode, zephyrApiToken.getValue().toString());
                if (response == null) {
                    ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                            "execute – skip non-Zephyr", "testCaseKey non trovato",
                            "resultId=" + info.resultId, null);
                    continue;
                }
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "ZephyrReporter – response: exec=" + execToUse,
                        "Sent report for " + info, response, null);

            } catch (Exception e) {
                allSuccess = false;
                error = e.getMessage();
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "Errore durante ZephyrReporter", "Info: " + info, e.toString(), null);
            }
        }
        // --- Conteggi
        int passedCount = 0;
        int failedCount = 0;
        for (TestsigmaApiClient.TestCaseInfo info : latestPerCase.values()) {
            JsonNode tcNode = nodeById.get(info.resultId);
            if (tcNode == null) continue;
            String rawResult = tcNode.path("result").asText();
            if ("SUCCESS".equals(rawResult)) passedCount++;
            else if ("FAILURE".equals(rawResult)) failedCount++;
        }
        int total = latestPerCase.size();
        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG, "Discord totals",
                "total=" + total + " passed=" + passedCount + " failed=" + failedCount, null, null);

        // --- Logica re-run / Discord
        if (isAutoReRunEnabled) {
            if (isReRun) {
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "Rilevato report finale (re-run con aggregazione)",
                        "isReRun=" + isReRun + ", isAutoReRunEnabled=" + isAutoReRunEnabled, null, null);
                if (Files.exists(summaryFile)) {
                    try {
                        JsonNode prev = OBJECT_MAPPER.readTree(summaryFile.toFile());
                        int prevPassed = prev.path("passed").asInt(0);
                        passedCount += prevPassed;
                        total = passedCount + failedCount;
                        Files.delete(summaryFile);
                        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                                "Aggregati conteggi precedenti",
                                "Passati=" + prevPassed + ", Falliti=" + prev.path("failed").asInt(0),
                                null, null);
                    } catch (IOException e) {
                        ZephyrLogUtils.logError("Summary file error",
                                "Errore lettura/cleanup summary", e.getMessage(), e, null);
                    }
                }
                if (notifyDiscord) {
                    String endDate = LocalDateTime.now()
                            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                    try {
                        discordNotifier.sendDiscordReport(cycleKey, endDate, passedCount, failedCount,
                                execToUse, runName, testsigmaToken.getValue().toString());
                        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                                "Discord webhook – report inviato",
                                "Totale Passati=" + passedCount + ", Falliti=" + failedCount, null, null);
                    } catch (Exception e) {
                        allSuccess = false;
                        error = "Errore durante l'invio della notifica a Discord: " + e.getMessage();
                        ZephyrLogUtils.logError("Discord webhook – exception",
                                "Errore durante l'invio", error, e, null);
                    }
                }
            } else {
                ObjectNode summary = OBJECT_MAPPER.createObjectNode()
                        .put("passed", passedCount)
                        .put("failed", failedCount);
                try {
                    Files.createDirectories(summaryFile.getParent());
                    Files.write(summaryFile, summary.toString().getBytes(StandardCharsets.UTF_8));
                    ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                            "Salvato conteggi iniziali per re-run",
                            "Passati=" + passedCount + ", Falliti=" + failedCount,
                            summaryFile.toString(), null);
                } catch (IOException e) {
                    allSuccess = false;
                    error = "Errore durante il salvataggio del file di summary: " + e.getMessage();
                    ZephyrLogUtils.logError("Summary file error", "Errore salvataggio summary", error, e, null);
                }
            }
        } else {
            try {
                Files.deleteIfExists(summaryFile);
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "Pulizia summary file",
                        "AUTO_RERUN_ENABLED è false, summary file eliminato.", null, null);
            } catch (IOException e) {
                ZephyrLogUtils.logError("Summary file cleanup error",
                        "Errore durante la pulizia del summary file", e.getMessage(), e, null);
            }
            ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                    "Rilevato report (senza aggregazione)",
                    "isAutoReRunEnabled=" + isAutoReRunEnabled, null, null);
            if (notifyDiscord) {
                String endDate = LocalDateTime.now()
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                try {
                    discordNotifier.sendDiscordReport(cycleKey, endDate, passedCount, failedCount,
                            execToUse, runName, testsigmaToken.getValue().toString());
                    ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                            "Discord webhook – report inviato (non aggregato)",
                            "Totale Passati=" + passedCount + ", Falliti=" + failedCount, null, null);
                } catch (Exception e) {
                    allSuccess = false;
                    error = "Errore durante l'invio della notifica a Discord: " + e.getMessage();
                    ZephyrLogUtils.logError("Discord webhook – exception",
                            "Errore durante l'invio", error, e, null);
                }
            }
        }

        // --- Risultato finale
        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                "DEBUG Final Result", "allSuccess=" + allSuccess, null, null);
        if (allSuccess) {
            setSuccessMessage("Post Plan Hook correctly executed");
            return Result.SUCCESS;
        } else {
            setErrorMessage("ERROR: " + error);
            return Result.FAILED;
        }
    }
}
