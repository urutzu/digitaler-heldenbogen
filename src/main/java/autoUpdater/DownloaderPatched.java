package autoUpdater;

import autoUpdater.gui.UpdaterFrame;
import autoUpdater.helper.OnlineStatus;
import autoUpdater.helper.ServerNotAvailableException;
import autoUpdater.helper.Util;

import javax.swing.*;
import java.io.*;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Replacement for {@link autoUpdater.helper.Downloader}.
 * Changes:
 * - replaces the target file atomically ({@link Files#move} with REPLACE_EXISTING) instead of delete + rename,
 *   so a failed replacement never leaves the old file deleted
 * - retries the replacement for a while: on Windows, the target file stays locked until every process using it
 *   (e.g. the JVM that just exited to start this updater) is fully gone
 * - reports errors to the user instead of only printing a stack trace
 * - exposes the outcome via {@link #isSuccessful()}
 */
public class DownloaderPatched implements Runnable {
    private static final int REPLACE_ATTEMPTS = 40;
    private static final long REPLACE_RETRY_DELAY_MS = 500;

    private final URL dlUrl;
    private final File file;
    private final int fileSize;
    private final UpdaterFrame frame;
    private final OnlineStatus oStatus;
    private volatile boolean successful = false;

    public DownloaderPatched(OnlineStatus oStatus, File file, UpdaterFrame frame) {
        this.file = file;
        this.dlUrl = oStatus.getAktuelleUpdateUrl();
        this.fileSize = oStatus.getFileSize();
        this.frame = frame;
        this.oStatus = oStatus;
    }

    /**
     * @return true if the new file has been downloaded, verified and installed.
     */
    public boolean isSuccessful() {
        return successful;
    }

    private void setProgress(final int value) {
        SwingUtilities.invokeLater(() -> frame.updateJProgressBar(value));
    }

    private void setIndeterminate(final boolean indeterminate) {
        SwingUtilities.invokeLater(() -> frame.setIndeterminate(indeterminate));
    }

    private void setStatusText(final String text) {
        SwingUtilities.invokeLater(() -> frame.setStatusText(text));
    }

    private void setDownloadSpeedText(final String text) {
        SwingUtilities.invokeLater(() -> frame.setDownloadSpeedText(text));
    }

    @Override
    public void run() {
        File newFile = new File(file.getAbsolutePath() + ".temp");
        try {
            setIndeterminate(true);
            setStatusText("Verbinde zum Downloadserver!");
            setProgress(0);
            download(newFile);

            if (!Util.getMd5(newFile).equals(oStatus.getMd5Hash())) {
                throw new ServerNotAvailableException("Md5-Fehler");
            }

            setIndeterminate(true);
            setStatusText("Installiere Update ...");
            replaceFile(newFile);
            makeExecutable(file);
            successful = true;
            JOptionPane.showMessageDialog(frame, "Update erfolgreich!");
        } catch (DownloadCanceledException e) {
            System.err.println("[Updater] Download canceled by user");
        } catch (Exception e) {
            e.printStackTrace();
            JOptionPane.showMessageDialog(frame,
                    "Update fehlgeschlagen:\n" + e + "\n\nDatei: " + file.getAbsolutePath(),
                    "Update fehlgeschlagen", JOptionPane.ERROR_MESSAGE);
        } finally {
            if (newFile.exists() && !newFile.delete()) {
                newFile.deleteOnExit();
            }
        }
    }

    private void download(File newFile) throws IOException {
        byte[] buffer = new byte[4096];
        long total = 0;
        long totalAtLastSpeedUpdate = 0;
        long lastSpeedUpdate = System.currentTimeMillis();
        long nextSpeedUpdate = lastSpeedUpdate + 100;
        int lastProgress = 0;

        try (InputStream in = new BufferedInputStream(dlUrl.openStream());
             OutputStream out = new BufferedOutputStream(new FileOutputStream(newFile), buffer.length)) {
            setIndeterminate(false);
            setStatusText("Download gestartet!");
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
                total += n;

                long now = System.currentTimeMillis();
                if (now >= nextSpeedUpdate) {
                    long kbPerSecond = (total - totalAtLastSpeedUpdate) * 1000 / Math.max(1, now - lastSpeedUpdate) / 1024;
                    setDownloadSpeedText(kbPerSecond + " KB/s");
                    lastSpeedUpdate = now;
                    nextSpeedUpdate = now + 500;
                    totalAtLastSpeedUpdate = total;
                }

                if (fileSize > 0) {
                    int progress = (int) Math.min(99, total * 100 / (fileSize * 1024L));
                    if (progress > lastProgress) {
                        setProgress(progress);
                        lastProgress = progress;
                    }
                }

                if (frame.isClosed()) {
                    throw new DownloadCanceledException();
                }
            }
        }
        setStatusText("Download fertig!");
        setProgress(100);
    }

    /**
     * Atomically replaces {@link #file} with newFile. Retries while the target is locked
     * (Windows: still opened by a process that is shutting down).
     */
    private void replaceFile(File newFile) throws IOException, InterruptedException {
        IOException lastError = null;
        for (int attempt = 1; attempt <= REPLACE_ATTEMPTS; attempt++) {
            try {
                Files.move(newFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException e) {
                lastError = e;
                System.err.println("[Updater] Replacing " + file + " failed (attempt " + attempt + "/" + REPLACE_ATTEMPTS + "): " + e);
                if (attempt == 1) {
                    setStatusText("Warte auf Freigabe der Datei ...");
                }
                Thread.sleep(REPLACE_RETRY_DELAY_MS);
            }
        }
        throw lastError;
    }

    private static void makeExecutable(File file) {
        if (!System.getProperty("os.name").startsWith("Win")) {
            if (!file.setExecutable(true, false)) {
                System.err.println("[Updater] Could not make " + file + " executable");
            }
        }
    }

    private static class DownloadCanceledException extends IOException {
        DownloadCanceledException() {
            super("Download canceled");
        }
    }
}
