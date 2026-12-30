package net.lunix.exprepair;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** Writing and backing up expRepair's JSON files. */
final class JsonFiles {

    private static final DateTimeFormatter BAD_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private JsonFiles() {}

    /** Writes to a temp file first, then moves it into place, so a crash mid-write can't leave half a file. */
    static void write(Path path, String json) throws IOException {
        Files.createDirectories(path.getParent());
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(tmp, json);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Renames a file that couldn't be read to name.yyyyMMdd_HHmmss.bad, so the next save doesn't overwrite it. */
    static void keepBroken(Path path, Exception cause) {
        Path bad = path.resolveSibling(path.getFileName() + "." + LocalDateTime.now().format(BAD_STAMP) + ".bad");
        try {
            Files.move(path, bad, StandardCopyOption.REPLACE_EXISTING);
            RepairBlockers.LOGGER.warn("[expRepair] Could not read {} ({}); kept it as {}", path.getFileName(), cause.toString(), bad.getFileName());
        } catch (IOException e) {
            RepairBlockers.LOGGER.warn("[expRepair] Could not read {} ({}) or back it up: {}", path.getFileName(), cause.toString(), e.toString());
        }
    }
}
