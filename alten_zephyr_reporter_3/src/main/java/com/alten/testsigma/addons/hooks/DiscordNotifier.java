package com.alten.testsigma.addons.hooks;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.testsigma.sdk.RunResult;
import okhttp3.*;
import org.jfree.chart.ChartFactory;
import org.jfree.chart.JFreeChart;
import org.jfree.chart.plot.RingPlot;
import org.jfree.data.general.DefaultPieDataset;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class DiscordNotifier {

    private final RunResult runResult;
    private final String discordWebhookUrl;
    private final TestsigmaApiClient tsClient;
    private final ObjectMapper objectMapper;
    private final OkHttpClient httpClient;

    public DiscordNotifier(RunResult runResult,
                           String discordWebhookUrl,
                           TestsigmaApiClient tsClient,
                           ObjectMapper objectMapper) {
        this.runResult         = runResult;
        this.discordWebhookUrl = discordWebhookUrl;
        this.tsClient          = tsClient;
        this.objectMapper      = objectMapper;
        this.httpClient        = new OkHttpClient();
    }
    public void sendDiscordReport(String cycleKey, String endDate, int passedCount,
                                  int failedCount, String execution,
                                  String executionName, String apiToken) throws IOException {
        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                "DEBUG sendDiscordReport – start",
                "cycleKey=" + cycleKey +
                        " passed=" + passedCount +
                        " failed=" + failedCount +
                        " execution=" + execution,
                null, null);

        Path summary = ZephyrLogUtils.getDownloadDirectory().resolve("logs/")
                .resolve("summary_" + cycleKey + ".json");
        Files.deleteIfExists(summary);

        Path chartPath = generatePieChart(cycleKey, passedCount, failedCount);
        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                "DEBUG chart created", chartPath.toString(), null, null);

        String fileName = chartPath.getFileName().toString();
        int total       = passedCount + failedCount;
        double passPct  = total > 0 ? (passedCount * 100.0) / total : 0.0;
        double failPct  = total > 0 ? (failedCount * 100.0) / total : 0.0;
        String footerPct = String.format("✅ %.0f%% test passed   ❌ %.0f%% test failed", passPct, failPct);

        Map<String, String> deviceInfo = tsClient.fetchDeviceAndAppInfo2(apiToken);

        String deviceTitle     = deviceInfo.getOrDefault("title", "").trim().replaceAll("\\s+", " ");
        String osVersion       = deviceInfo.getOrDefault("osVersion", "").trim().replaceAll("\\s+", " ");
        String app             = deviceInfo.getOrDefault("app", "").trim().replaceAll("\\s+", " ");
        String applicationType = deviceInfo.getOrDefault("applicationType", "").trim().replaceAll("\\s+", " ");
        String browserVersion  = deviceInfo.getOrDefault("browserVersion", "").trim().replaceAll("\\s+", " ");

        boolean isWeb = "WebApplication".equalsIgnoreCase(applicationType);
        String appOrBrowserLine = isWeb
                ? String.format("**Browser version:** %s", browserVersion.isEmpty() ? "-" : browserVersion)
                : String.format("**App:** %s", app.isEmpty() ? "-" : app);

        String description = String.format(
                "**Test Cycle:** %s%n" +
                        "**Executed on:** %s%n" +
                        "**OS Version:** %s%n" +
                        "%s%n" +
                        "**End Time:** %s%n%n" +
                        "**Total:** %d",
                cycleKey, deviceTitle, osVersion, appOrBrowserLine, endDate, total);

        Map<String, Object> payloadMap = new LinkedHashMap<>();
        payloadMap.put("username",
                (executionName != null && !executionName.isBlank()) ? executionName : "Unnamed Test Plan");
        payloadMap.put("avatar_url", "https://img.icons8.com/color/48/000000/combo-chart.png");

        Map<String, Object> richEmbed = DiscordEmbed.builder()
                .title("Test Execution Report")
                .author(
                        (executionName != null && !executionName.isBlank()) ? executionName : "Unnamed Test Plan",
                        "",
                        "https://img.icons8.com/color/48/000000/combo-chart.png")
                .description(description)
                .addField("Passed", String.valueOf(passedCount), true)
                .addField("Failed", String.valueOf(failedCount), true)
                .addField("Details",
                        "Per maggiori info:\n[Clicca qui](" +
                                "https://app.testsigma.com/ui/td/results/" +
                                runResult.getExecutionId() + "/runs/" + execution + ")", false)
                .image("attachment://" + fileName)
                .footer(footerPct)
                .timestamp(Instant.now().toString())
                .toMap();

        payloadMap.put("embeds", List.of(richEmbed));
        String payload = objectMapper.writeValueAsString(payloadMap);

        ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                "DEBUG discord payload", payload, null, null);

        OkHttpClient clientWithTimeout = httpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .writeTimeout(Duration.ofSeconds(10))
                .readTimeout(Duration.ofSeconds(30))
                .callTimeout(Duration.ofSeconds(60))
                .build();

        RequestBody body = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("payload_json", payload)
                .addFormDataPart("file", chartPath.getFileName().toString(),
                        RequestBody.create(chartPath.toFile(), MediaType.get("image/png")))
                .build();

        Request req = new Request.Builder()
                .url(discordWebhookUrl)
                .post(body)
                .build();

        try (Response resp = clientWithTimeout.newCall(req).execute()) {
            String respBody = resp.body().string();
            ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                    "DEBUG Discord response", "code=" + resp.code(), respBody, null);
            if (!resp.isSuccessful()) {
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "Discord webhook – HTTP error", "Code=" + resp.code(), respBody, null);
            } else {
                ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                        "Discord webhook – success", "Notifica inviata con grafico", respBody, null);
                Files.deleteIfExists(chartPath);
            }
        }
    }
    private Path generatePieChart(String cycleKey, int passedCount, int failedCount) throws IOException {
        Path logDir = ZephyrLogUtils.getDownloadDirectory().resolve("logs");
        Files.createDirectories(logDir);

        try (DirectoryStream<Path> ds = Files.newDirectoryStream(logDir, "chart_*.png")) {
            for (Path old : ds) {
                Files.deleteIfExists(old);
            }
        }

        DefaultPieDataset dataset = new DefaultPieDataset();
        dataset.setValue("Passed", passedCount);
        dataset.setValue("Failed", failedCount);

        JFreeChart chart = ChartFactory.createRingChart(null, dataset, false, false, false);
        chart.setBackgroundPaint(new Color(0, 0, 0, 0));
        chart.setAntiAlias(true);

        RingPlot plot = (RingPlot) chart.getPlot();
        plot.setBackgroundPaint(new Color(0, 0, 0, 0));
        plot.setOutlineVisible(false);
        plot.setShadowPaint(null);
        plot.setSectionDepth(0.5);
        plot.setSeparatorPaint(new Color(0, 0, 0, 0));
        plot.setSectionPaint("Passed", new Color(0x4CAF50));
        plot.setSectionPaint("Failed", new Color(0xF44336));
        plot.setLabelGenerator(null);
        plot.setLabelLinksVisible(false);
        plot.setInteriorGap(0.04);

        int size = 250;
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = img.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,  RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setComposite(AlphaComposite.Clear);
        g2.fillRect(0, 0, size, size);
        g2.setComposite(AlphaComposite.SrcOver);
        chart.draw(g2, new Rectangle2D.Double(0, 0, size, size), null, null);
        g2.dispose();

        ImageIO.setUseCache(false);
        String fileName = "chart_" + cycleKey + "_" + System.currentTimeMillis() + ".png";
        Path chartPath  = logDir.resolve(fileName);
        ImageIO.write(img, "PNG", chartPath.toFile());

        if (!Files.exists(chartPath)) {
            ZephyrLogUtils.logToFile(ZephyrLogUtils.FILE_LOG,
                    "Grafico non creato", chartPath.toString(), null, null);
            throw new IOException("Pie chart non creato");
        }
        return chartPath;
    }


    public static class DiscordEmbed {
        private final Map<String, Object> data   = new LinkedHashMap<>();
        private final List<Map<String, Object>> fields = new ArrayList<>();

        private DiscordEmbed() {}

        public static DiscordEmbed builder() { return new DiscordEmbed(); }

        public DiscordEmbed title(String t)       { data.put("title", t);       return this; }
        public DiscordEmbed description(String d) { data.put("description", d); return this; }
        public DiscordEmbed image(String url)     { data.put("image", Map.of("url", url)); return this; }
        public DiscordEmbed timestamp(String ts)  { data.put("timestamp", ts);  return this; }

        public DiscordEmbed author(String name, String url, String iconUrl) {
            data.put("author", Map.of("name", name, "url", url, "icon_url", iconUrl));
            return this;
        }
        public DiscordEmbed footer(String text) {
            data.put("footer", Map.of("text", text));
            return this;
        }
        public DiscordEmbed addField(String name, String value, boolean inline) {
            fields.add(Map.of("name", name, "value", value, "inline", inline));
            return this;
        }
        public Map<String, Object> toMap() {
            data.put("fields", fields);
            data.put("timestamp", Instant.now().toString());
            return data;
        }
    }
}
