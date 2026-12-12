package de.zettelmuseum.bin2vid;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Runs the bundled, statically linked ARM64 FFmpeg executable.
 *
 * The executable is packaged as libffmpeg.so only so Android extracts it
 * into the app-private nativeLibraryDir. It is an executable, not a JNI
 * shared library, and must never be passed to System.loadLibrary().
 */
public final class FfmpegRunner {
    private static final long TIMEOUT_MINUTES = 10L;
    private static final int MAX_LOG_BYTES = 1024 * 1024;

    private FfmpegRunner() { }

    public static Result run(Context context, File workingDirectory,
                             String... arguments)
            throws IOException, InterruptedException {
        if (context == null || workingDirectory == null || arguments == null) {
            throw new IllegalArgumentException("FFmpeg context, directory and arguments are required.");
        }

        File executable = new File(
                context.getApplicationInfo().nativeLibraryDir, "libffmpeg.so");
        if (!executable.isFile()) {
            throw new IOException("Bundled FFmpeg executable is missing: " + executable);
        }
        if (!workingDirectory.exists() && !workingDirectory.mkdirs()) {
            throw new IOException("Cannot create FFmpeg working directory: " + workingDirectory);
        }
        if (!workingDirectory.isDirectory()) {
            throw new IOException("FFmpeg working path is not a directory: " + workingDirectory);
        }

        File home = new File(context.getFilesDir(), "bin2vid-home");
        File tmp = new File(home, "tmp");
        if (!home.exists() && !home.mkdirs()) {
            throw new IOException("Cannot create FFmpeg HOME: " + home);
        }
        if (!tmp.exists() && !tmp.mkdirs()) {
            throw new IOException("Cannot create FFmpeg TMPDIR: " + tmp);
        }

        File log = File.createTempFile("ffmpeg-", ".log", tmp);
        ArrayList<String> command = new ArrayList<>();
        command.add("/system/bin/sh");
        command.add("-c");
        command.add("target=\"$1\"; binary=\"$2\"; shift 2; exec -a \"$target\" \"$binary\" \"$@\"");
        command.add("bin2vid");
        command.add(new File(workingDirectory, "ffmpeg").getAbsolutePath());
        command.add(executable.getAbsolutePath());
        for (String argument : arguments) {
            if (argument == null) {
                throw new IllegalArgumentException("FFmpeg arguments must not contain null.");
            }
            command.add(argument);
        }

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workingDirectory);
        builder.redirectErrorStream(true);
        builder.redirectOutput(log);
        builder.redirectInput(new File("/dev/null"));
        builder.environment().put("HOME", home.getAbsolutePath());
        builder.environment().put("TMPDIR", tmp.getAbsolutePath());
        builder.environment().put("USER", "Bin2Vid");
        builder.environment().put("LOGNAME", "Bin2Vid");
        builder.environment().put("USERNAME", "Bin2Vid");

        int exitCode;
        try {
            Process process = builder.start();
            if (!process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                process.waitFor();
                throw new IOException("FFmpeg exceeded the 10-minute execution limit.");
            }
            exitCode = process.exitValue();
            return new Result(exitCode, readLog(log));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            log.delete();
        }
    }

    private static String readLog(File file) throws IOException {
        try (InputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int count;
            while ((count = input.read(buffer)) != -1) {
                int keep = Math.min(count, MAX_LOG_BYTES - total);
                if (keep > 0) {
                    output.write(buffer, 0, keep);
                    total += keep;
                }
            }
            return output.toString("UTF-8");
        }
    }

    public static final class Result {
        public final int exitCode;
        public final String output;

        private Result(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }

        public boolean isSuccess() {
            return exitCode == 0;
        }
    }
}
