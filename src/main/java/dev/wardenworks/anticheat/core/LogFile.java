package dev.wardenworks.anticheat.core;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** logs/wardenworks-anti-cheat/YYYY-MM-DD.log, written on its own thread so the server never waits on the disk. */
public final class LogFile {
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
	private static ExecutorService writer;
	private static Path dir;
	private static LocalDate day;
	private static BufferedWriter out;

	private LogFile() {
	}

	public static synchronized void start(Path gameDir) {
		stop();
		dir = gameDir.resolve("logs").resolve("wardenworks-anti-cheat");
		writer = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "WardenWorks Anti-Cheat log");
			t.setDaemon(true);
			return t;
		});
	}

	public static synchronized void stop() {
		if (writer == null) return;
		ExecutorService w = writer;
		writer = null;
		w.execute(LogFile::close);
		w.shutdown();
		try {
			w.awaitTermination(5, TimeUnit.SECONDS);
		} catch (InterruptedException ignored) {
			Thread.currentThread().interrupt();
		}
	}

	/** Writes one line (or a few) with the time in front. */
	public static void write(String text) {
		ExecutorService w = writer;
		if (w == null) return;
		LocalTime now = LocalTime.now();
		LocalDate today = LocalDate.now();
		try {
			w.execute(() -> append(today, TIME.format(now) + " " + text));
		} catch (RuntimeException ignored) {
			// shutting down
		}
	}

	private static void append(LocalDate today, String line) {
		try {
			if (out == null || !today.equals(day)) {
				close();
				Files.createDirectories(dir);
				out = Files.newBufferedWriter(dir.resolve(today + ".log"), StandardCharsets.UTF_8,
						StandardOpenOption.CREATE, StandardOpenOption.APPEND);
				day = today;
			}
			out.write(line);
			out.newLine();
			out.flush();
		} catch (IOException e) {
			AntiCheat.LOG.warn("Couldn't write the log: {}", e.toString());
		}
	}

	private static void close() {
		if (out == null) return;
		try {
			out.close();
		} catch (IOException ignored) {
		}
		out = null;
	}

	/** The folder, for /anticheat info. */
	public static String folder() {
		return "logs/wardenworks-anti-cheat/";
	}
}
