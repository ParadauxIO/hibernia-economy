package net.democracycraft.inttests.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Stops and restarts the runner-owned Paper (the {@code restart} profile only, never an external
 * server). Mirrors what {@code ServerRestartTest} does inline, for tests that need to act between
 * the stop signal and the exit.
 */
public final class PaperRestart {

    private static final Duration READY = Duration.ofSeconds(120);

    /** The runner's server directory; its parent holds {@code server.log}. */
    public static Path serverDir() {
        return Path.of(System.getenv("IT_SERVER_DIR"));
    }

    public static Path runLog() {
        return serverDir().getParent().resolve("server.log");
    }

    public static ProcessHandle runnerPaper() {
        ProcessHandle paper = ProcessHandle.of(Long.parseLong(System.getenv("IT_PAPER_PID"))).orElseThrow();
        if (!paper.isAlive()) throw new IllegalStateException("runner-owned Paper is not running");
        return paper;
    }

    /** Ask the server to stop the way an operator's {@code kill} would (SIGTERM), without waiting. */
    public static void requestStop(ProcessHandle paper) {
        if (!paper.destroy()) throw new IllegalStateException("SIGTERM was not accepted for disposable Paper");
    }

    public static void awaitExit(ProcessHandle paper, Duration timeout) throws Exception {
        paper.onExit().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Wait until the server log (from {@code fromOffset}) contains {@code text}. */
    public static void awaitLog(String text, long fromOffset, Duration timeout) {
        Await.until("the server log to contain \"" + text + "\"", () -> {
            try {
                String log = Files.readString(runLog());
                return log.length() > fromOffset && log.substring((int) fromOffset).contains(text);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }, Boolean::booleanValue, timeout);
    }

    public static long logLength() {
        try {
            return Files.readString(runLog()).length();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public static String logFrom(long offset) {
        try {
            return Files.readString(runLog()).substring((int) offset);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** Start the same server again in its own directory and wait for RCON. */
    public static Process start() throws IOException {
        Path server = serverDir();
        Process restarted = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xms1G", "-Xmx2G", "-Dcom.mojang.eula.agree=true", "-jar", System.getenv("IT_PAPER_JAR"), "--nogui")
                .directory(server.toFile()).redirectErrorStream(true)
                .redirectOutput(server.getParent().resolve("server-restart.log").toFile()).start();
        Await.until("restarted Paper RCON ready", () -> {
            if (!restarted.isAlive()) throw new AssertionError("Restarted Paper exited: " + restarted.exitValue());
            try {
                return RconClient.send("diag runtime");
            } catch (RuntimeException unavailable) {
                return "starting";
            }
        }, response -> response.contains("minecraft=26.3"), READY);
        return restarted;
    }

    /** Stop a server this class started. */
    public static void stop(Process restarted) throws InterruptedException {
        restarted.destroy();
        if (!restarted.waitFor(60, TimeUnit.SECONDS)) {
            restarted.destroyForcibly();
            restarted.waitFor(10, TimeUnit.SECONDS);
            throw new AssertionError("Restarted Paper required forced shutdown");
        }
    }

    private PaperRestart() {}
}
