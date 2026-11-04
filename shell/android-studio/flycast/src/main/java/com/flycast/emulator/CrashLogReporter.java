package com.flycast.emulator;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.preference.PreferenceManager;
import android.util.Log;

import com.flycast.emulator.config.Config;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Persists application errors before uploading them. Uncaught exceptions and native crash logs
 * are therefore retained across process restarts and are retried when the network is available.
 */
public final class CrashLogReporter {
    private static final String TAG = "flycast/CrashLog";
    private static final String LOG_ENDPOINT = "https://mpgame.lxyong.com/api/user/log";
    private static final String APP_CHANNEL = "flycast-android";
    private static final String NATIVE_CRASH_LIST = "flycast-crashes.txt";
    private static final String PENDING_DIRECTORY = "pending-error-logs";
    private static final String REPORTER_PREFERENCES = "flycast-crash-log-reporter";
    private static final String LAST_LAUNCH_CONTEXT = "last-launch-context";
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 5_000;
    private static final int MAX_PENDING_REPORTS = 30;
    private static final int MAX_DETAIL_CHARS = 32_000;

    private static final Object FILE_LOCK = new Object();
    private static final AtomicLong FILE_SEQUENCE = new AtomicLong();
    private static final ExecutorService UPLOAD_EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "FlycastLogUpload");
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private static volatile Context appContext;
    private static volatile File pendingDirectory;
    private static volatile String launchContextJson = "";
    private static volatile boolean initialized;

    private CrashLogReporter() {
    }

    public static void initialize(Context context) {
        if (initialized) {
            return;
        }

        synchronized (CrashLogReporter.class) {
            if (initialized) {
                return;
            }

            try {
                appContext = context.getApplicationContext();
                pendingDirectory = new File(appContext.getNoBackupFilesDir(), PENDING_DIRECTORY);
                launchContextJson = appContext
                        .getSharedPreferences(REPORTER_PREFERENCES, Context.MODE_PRIVATE)
                        .getString(LAST_LAUNCH_CONTEXT, "");
                if (!pendingDirectory.exists() && !pendingDirectory.mkdirs()) {
                    Log.w(TAG, "Unable to create pending log directory");
                }

                installUncaughtExceptionHandler();
                initialized = true;
            } catch (Throwable error) {
                Log.e(TAG, "Unable to initialize crash logging", error);
            }
        }

        if (initialized) {
            try {
                importNativeCrashLogs();
            } catch (Throwable error) {
                Log.w(TAG, "Unable to import native crash logs", error);
            }
            scheduleUpload();
        }
    }

    /** Records the files and source information supplied by the current launch intent. */
    public static void updateLaunchContext(
            Intent intent,
            String referrer,
            String callingPackage) {
        Context context = appContext;
        if (!initialized || context == null || intent == null) {
            return;
        }

        try {
            JSONObject launch = new JSONObject();
            launch.put("recordedAt", System.currentTimeMillis());
            putIfNotEmpty(launch, "action", intent.getAction());
            putIfNotEmpty(launch, "dataUri", intent.getDataString());
            putIfNotEmpty(launch, "mimeType", intent.getType());
            putIfNotEmpty(launch, "referrer", referrer);
            putIfNotEmpty(launch, "callingPackage", callingPackage);
            if (intent.getComponent() != null) {
                launch.put("component", intent.getComponent().flattenToShortString());
            }
            launch.put("flags", intent.getFlags());

            if (intent.getCategories() != null && !intent.getCategories().isEmpty()) {
                launch.put("categories", new JSONArray(intent.getCategories()));
            }

            JSONObject knownFiles = new JSONObject();
            putIntentStringExtra(intent, knownFiles, "gameFile");
            putIntentStringExtra(intent, knownFiles, "homeDir");
            putIntentStringExtra(intent, knownFiles, "cheatsPath");
            if (knownFiles.length() > 0) {
                launch.put("files", knownFiles);
            }

            JSONArray clipUris = new JSONArray();
            if (intent.getClipData() != null) {
                int count = Math.min(intent.getClipData().getItemCount(), 10);
                for (int index = 0; index < count; index++) {
                    Uri uri = intent.getClipData().getItemAt(index).getUri();
                    if (uri != null) {
                        clipUris.put(truncate(uri.toString()));
                    }
                }
            }
            if (clipUris.length() > 0) {
                launch.put("clipDataUris", clipUris);
            }

            JSONObject relatedExtras = relatedPathExtras(intent.getExtras());
            if (relatedExtras.length() > 0) {
                launch.put("relatedExtras", relatedExtras);
            }

            launchContextJson = launch.toString();
            boolean saved = context
                    .getSharedPreferences(REPORTER_PREFERENCES, Context.MODE_PRIVATE)
                    .edit()
                    .putString(LAST_LAUNCH_CONTEXT, launchContextJson)
                    .commit();
            if (!saved) {
                Log.w(TAG, "Unable to persist launch context");
            }
        } catch (Throwable error) {
            Log.w(TAG, "Unable to record launch context", error);
        }
    }

    public static void reportError(String event, String message) {
        reportError(event, message, null);
    }

    public static void reportError(String event, String message, Throwable error) {
        Context context = appContext;
        if (!initialized || context == null) {
            return;
        }

        try {
            JSONObject data = createBaseData("error", message);
            if (error != null) {
                data.put("exception", error.getClass().getName());
                data.put("stack", truncate(stackTraceOf(error)));
            }
            data.put("thread", Thread.currentThread().getName());
            if (persistReport(createEnvelope(normalizeEvent(event), data))) {
                scheduleUpload();
            }
        } catch (Throwable reportingError) {
            Log.e(TAG, "Unable to persist error log", reportingError);
        }
    }

    private static void installUncaughtExceptionHandler() {
        final Thread.UncaughtExceptionHandler previousHandler =
                Thread.getDefaultUncaughtExceptionHandler();

        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                JSONObject data = createBaseData("java_crash", error.toString());
                data.put("exception", error.getClass().getName());
                data.put("stack", truncate(stackTraceOf(error)));
                data.put("thread", thread.getName());
                persistReport(createEnvelope(normalizeEvent("java_crash"), data));
            } catch (Throwable reportingError) {
                Log.e(TAG, "Unable to persist uncaught exception", reportingError);
            } finally {
                if (previousHandler != null) {
                    previousHandler.uncaughtException(thread, error);
                } else {
                    android.os.Process.killProcess(android.os.Process.myPid());
                    System.exit(10);
                }
            }
        });
    }

    private static JSONObject createBaseData(String type, String message) throws JSONException {
        JSONObject data = new JSONObject();
        data.put("type", type);
        data.put("message", message == null ? "" : truncate(message));
        data.put("occurredAt", System.currentTimeMillis());
        data.put("app", appInfo());
        data.put("device", deviceInfo());
        String currentLaunchContext = launchContextJson;
        if (currentLaunchContext != null && !currentLaunchContext.isEmpty()) {
            data.put("launch", new JSONObject(currentLaunchContext));
        }
        return data;
    }

    private static void putIfNotEmpty(JSONObject target, String key, String value)
            throws JSONException {
        if (value != null && !value.trim().isEmpty()) {
            target.put(key, truncate(value));
        }
    }

    private static void putIntentStringExtra(Intent intent, JSONObject target, String key)
            throws JSONException {
        String value = intent.getStringExtra(key);
        if (value != null && !value.trim().isEmpty()) {
            target.put(key, truncate(value));
        }
    }

    private static JSONObject relatedPathExtras(Bundle extras) {
        JSONObject result = new JSONObject();
        if (extras == null) {
            return result;
        }

        for (String key : extras.keySet()) {
            if (!isLaunchRelatedKey(key)) {
                continue;
            }
            try {
                Object value = extras.get(key);
                Object jsonValue = safeExtraValue(value);
                if (jsonValue != null) {
                    result.put(key, jsonValue);
                }
            } catch (Throwable error) {
                Log.w(TAG, "Unable to read launch extra " + key, error);
            }
        }
        return result;
    }

    private static boolean isLaunchRelatedKey(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.toLowerCase(Locale.ROOT);
        return normalized.contains("game") ||
                normalized.contains("rom") ||
                normalized.contains("file") ||
                normalized.contains("path") ||
                normalized.contains("uri") ||
                normalized.contains("directory") ||
                normalized.contains("dir") ||
                normalized.contains("cheat") ||
                normalized.contains("titleid");
    }

    private static Object safeExtraValue(Object value) {
        if (value instanceof CharSequence || value instanceof Uri) {
            return truncate(value.toString());
        }
        if (value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof String[]) {
            JSONArray values = new JSONArray();
            String[] strings = (String[]) value;
            for (int index = 0; index < Math.min(strings.length, 10); index++) {
                values.put(truncate(strings[index]));
            }
            return values;
        }
        return null;
    }

    private static JSONObject createEnvelope(String event, JSONObject data) throws JSONException {
        JSONObject envelope = new JSONObject();
        envelope.put("event", event);
        envelope.put("data", data);
        return envelope;
    }

    private static String normalizeEvent(String event) {
        String suffix = event == null ? "error" : event.trim();
        if (suffix.isEmpty()) {
            suffix = "error";
        }
        return suffix.startsWith("app_") ? suffix : "app_flycast_" + suffix;
    }

    private static JSONObject appInfo() throws JSONException {
        JSONObject info = new JSONObject();
        Context context = appContext;
        if (context == null) {
            return info;
        }

        info.put("applicationId", context.getPackageName());
        info.put("channel", APP_CHANNEL);
        try {
            PackageInfo packageInfo = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            info.put("versionName", packageInfo.versionName == null ? "" : packageInfo.versionName);
            long versionCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? packageInfo.getLongVersionCode()
                    : packageInfo.versionCode;
            info.put("versionCode", versionCode);
        } catch (Exception error) {
            Log.w(TAG, "Unable to read package version", error);
        }
        return info;
    }

    private static JSONObject deviceInfo() throws JSONException {
        JSONObject info = new JSONObject();
        info.put("manufacturer", Build.MANUFACTURER);
        info.put("model", Build.MODEL);
        info.put("device", Build.DEVICE);
        info.put("androidRelease", Build.VERSION.RELEASE);
        info.put("sdk", Build.VERSION.SDK_INT);
        info.put("abis", new JSONArray(Arrays.asList(Build.SUPPORTED_ABIS)));
        info.put("locale", Locale.getDefault().toLanguageTag());
        return info;
    }

    private static boolean persistReport(JSONObject report) {
        File directory = pendingDirectory;
        if (directory == null) {
            return false;
        }

        synchronized (FILE_LOCK) {
            if (!directory.exists() && !directory.mkdirs()) {
                return false;
            }

            String fileName = System.currentTimeMillis() + "-" +
                    FILE_SEQUENCE.incrementAndGet() + ".json";
            File destination = new File(directory, fileName);
            File temporary = new File(directory, fileName + ".tmp");
            byte[] bytes = report.toString().getBytes(StandardCharsets.UTF_8);

            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(bytes);
                output.flush();
                output.getFD().sync();
            } catch (IOException error) {
                temporary.delete();
                Log.e(TAG, "Unable to write pending error log", error);
                return false;
            }

            if (!temporary.renameTo(destination)) {
                temporary.delete();
                Log.e(TAG, "Unable to commit pending error log");
                return false;
            }

            trimPendingReports(directory);
            return true;
        }
    }

    private static void trimPendingReports(File directory) {
        File[] files = pendingReportFiles(directory);
        int filesToDelete = files.length - MAX_PENDING_REPORTS;
        for (int index = 0; index < filesToDelete; index++) {
            files[index].delete();
        }
    }

    private static void scheduleUpload() {
        UPLOAD_EXECUTOR.execute(CrashLogReporter::uploadPendingReports);
    }

    private static void uploadPendingReports() {
        File directory = pendingDirectory;
        if (directory == null) {
            return;
        }

        for (File report : pendingReportFiles(directory)) {
            int status = uploadReport(report);
            if (status >= 200 && status < 300) {
                report.delete();
            } else if (status >= 400 && status < 500) {
                Log.w(TAG, "Dropping rejected error log, HTTP " + status);
                report.delete();
            } else {
                return;
            }
        }
    }

    private static int uploadReport(File report) {
        HttpURLConnection connection = null;
        try {
            byte[] payload = readBytes(report);
            connection = (HttpURLConnection) new URL(LOG_ENDPOINT).openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(payload.length);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("app-channel", APP_CHANNEL);
            connection.setRequestProperty("app-platform", "android");
            connection.setRequestProperty("device-type", "app");
            connection.setRequestProperty("app-version", getVersionName());
            connection.setRequestProperty("User-Agent", "Flycast-Android/" + getVersionName());

            try (OutputStream output = connection.getOutputStream()) {
                output.write(payload);
            }

            int status = connection.getResponseCode();
            InputStream response = status >= 400
                    ? connection.getErrorStream()
                    : connection.getInputStream();
            if (response != null) {
                try (InputStream ignored = response) {
                    byte[] buffer = new byte[512];
                    while (ignored.read(buffer) != -1) {
                        // Drain the response so the connection can be reused cleanly.
                    }
                }
            }
            return status;
        } catch (Exception error) {
            Log.w(TAG, "Error log upload deferred", error);
            return -1;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String getVersionName() {
        Context context = appContext;
        if (context == null) {
            return "";
        }
        try {
            PackageInfo packageInfo = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return packageInfo.versionName == null ? "" : packageInfo.versionName;
        } catch (Exception error) {
            return "";
        }
    }

    private static File[] pendingReportFiles(File directory) {
        File[] files = directory.listFiles((dir, name) -> name.endsWith(".json"));
        if (files == null) {
            return new File[0];
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        return files;
    }

    private static byte[] readBytes(File file) throws IOException {
        long length = file.length();
        if (length > Integer.MAX_VALUE) {
            throw new IOException("Pending error log is too large");
        }

        byte[] bytes = new byte[(int) length];
        int offset = 0;
        try (FileInputStream input = new FileInputStream(file)) {
            while (offset < bytes.length) {
                int count = input.read(bytes, offset, bytes.length - offset);
                if (count < 0) {
                    break;
                }
                offset += count;
            }
        }
        if (offset != bytes.length) {
            throw new IOException("Unable to read complete pending error log");
        }
        return bytes;
    }

    private static void importNativeCrashLogs() {
        Context context = appContext;
        if (context == null) {
            return;
        }

        Set<String> directories = new LinkedHashSet<>();
        addDirectory(directories, context.getFilesDir());
        addDirectory(directories, context.getExternalFilesDir(null));

        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        String configuredHome = preferences.getString(Config.pref_home, "");
        if (configuredHome != null && !configuredHome.trim().isEmpty()) {
            addDirectory(directories, new File(configuredHome.trim()));
        }

        for (String directory : directories) {
            importNativeCrashList(new File(directory, NATIVE_CRASH_LIST));
        }
    }

    private static void addDirectory(Set<String> directories, File directory) {
        if (directory == null) {
            return;
        }
        try {
            directories.add(directory.getCanonicalPath());
        } catch (IOException error) {
            directories.add(directory.getAbsolutePath());
        }
    }

    private static void importNativeCrashList(File crashList) {
        if (!crashList.isFile()) {
            return;
        }

        List<String> remainingEntries = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new FileReader(crashList))) {
            String dumpPath;
            while ((dumpPath = reader.readLine()) != null) {
                dumpPath = dumpPath.trim();
                if (dumpPath.isEmpty()) {
                    continue;
                }
                if (!importNativeCrash(dumpPath)) {
                    remainingEntries.add(dumpPath);
                }
            }
        } catch (IOException error) {
            Log.w(TAG, "Unable to read native crash list " + crashList, error);
            return;
        }

        if (remainingEntries.isEmpty()) {
            crashList.delete();
            return;
        }

        try (BufferedWriter writer = new BufferedWriter(new FileWriter(crashList, false))) {
            for (String entry : remainingEntries) {
                writer.write(entry);
                writer.newLine();
            }
        } catch (IOException error) {
            Log.w(TAG, "Unable to update native crash list " + crashList, error);
        }
    }

    private static boolean importNativeCrash(String dumpPath) {
        File dumpFile = new File(dumpPath);
        String path = dumpFile.getAbsolutePath();
        int extensionIndex = path.lastIndexOf('.');
        File logFile = new File(extensionIndex >= 0
                ? path.substring(0, extensionIndex + 1) + "log"
                : path + ".log");

        try {
            JSONObject data = createBaseData("native_crash", "Native crash from previous session");
            data.put("dumpFile", dumpFile.getName());
            data.put("nativeLog", logFile.isFile() ? readText(logFile) : "");
            if (!persistReport(createEnvelope(normalizeEvent("native_crash"), data))) {
                return false;
            }
            dumpFile.delete();
            logFile.delete();
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "Unable to import native crash " + dumpPath, error);
            return false;
        }
    }

    private static String readText(File file) throws IOException {
        StringBuilder text = new StringBuilder();
        char[] buffer = new char[2_048];
        try (InputStreamReader reader = new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8)) {
            int count;
            while (text.length() < MAX_DETAIL_CHARS && (count = reader.read(buffer)) >= 0) {
                int remaining = MAX_DETAIL_CHARS - text.length();
                text.append(buffer, 0, Math.min(count, remaining));
            }
        }
        return text.toString();
    }

    private static String stackTraceOf(Throwable error) {
        StringWriter output = new StringWriter();
        error.printStackTrace(new PrintWriter(output));
        return output.toString();
    }

    private static String truncate(String value) {
        if (value == null || value.length() <= MAX_DETAIL_CHARS) {
            return value == null ? "" : value;
        }
        return value.substring(0, MAX_DETAIL_CHARS) + "\n[truncated]";
    }
}
