package com.alten.testsigma.addons.hooks;

import java.io.*;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

public class ZephyrLogUtils {

    public static final String FILE_LOG = getZephyrLogFile().toString();
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    public static void logToFile(String filePath, String title, String summary, String data, Map<String,String> extraFields) {
        Path log = getZephyrLogFile();
        File logFile = new File(log.toAbsolutePath().toString());
        File parentDir = logFile.getParentFile();
        if (parentDir != null && !parentDir.exists()) {
            parentDir.mkdirs(); // crea "logs"
        }

        String timestamp = LocalDateTime.now().format(TS_FORMAT);
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(logFile, true))) {
            writer.write("==== " + title + " ====\n");
            writer.write("Timestamp: " + timestamp + "\n");
            writer.write("Summary  : " + summary + "\n");
            writer.write("Payload  :\n" + data + "\n");

            if (extraFields != null && !extraFields.isEmpty()) {
                writer.write("Extra Fields:\n");
                for (Map.Entry<String,String> e : extraFields.entrySet()) {
                    writer.write("  - " + e.getKey() + " = " + e.getValue() + "\n");
                }
            }
            writer.write("\n");
        } catch (IOException e) {
            // in caso di failure nel log
            System.err.println("Log failed: " + e.getMessage());
            e.printStackTrace();
        }
    }
    public static void logError(String title, String summary, String data, Throwable t, Map<String,String> extraFields) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        String stackTrace = sw.toString();

        //mappa degli extra
        Map<String,String> extras = new java.util.HashMap<>();
        if (extraFields != null) {
            extras.putAll(extraFields);
        }
        extras.put("exceptionMessage", t.getMessage());
        extras.put("stackTrace", stackTrace);

        logToFile(FILE_LOG, title, summary, data, extras);
    }
    public static Path getDownloadDirectory() {
        String osName = System.getProperty("os.name").toLowerCase();
        String userHome = System.getProperty("user.home");
        String sudoUser = System.getenv("SUDO_USER");
        if (sudoUser != null && !sudoUser.isEmpty()) {
            // home dell'utente originale
            return Paths.get("/Users", sudoUser, "Downloads");
        }
        if (osName.contains("win")) {
            String userProfile = System.getenv("USERPROFILE");
            if (userProfile != null && !userProfile.isEmpty()) {
                return Paths.get(userProfile, "Downloads");
            } else {
                return Paths.get(userHome, "Downloads");
            }
        } else if (osName.contains("mac")) {
            return Paths.get(userHome, "Downloads");
        } else if (osName.contains("nix") || osName.contains("nux") || osName.contains("aix")) {
            return Paths.get(userHome, "Downloads");
        } else {
            // Altri OS, fallback generico
            return Paths.get(userHome, "Downloads");
        }
    }
    public static Path getZephyrLogFile() {
        return getDownloadDirectory()
                .resolve("logs")
                .resolve("zephyr.log");
    }
    public static String normalizeKey(String s) {
        if (s == null) return null;
        String noDiacritics = Normalizer
                .normalize(s, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "");
        String filtered = noDiacritics.replaceAll("[^\\p{Alnum}_-]+", "");
        return filtered.toLowerCase();
    }
}
