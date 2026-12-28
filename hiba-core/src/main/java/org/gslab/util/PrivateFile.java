package org.gslab.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 建立只有自己能讀的檔案（金鑰用）。檔案已存在就丟 FileAlreadyExistsException，絕不覆蓋。 */
public final class PrivateFile {
    private PrivateFile() {}

    public static void create(Path file, String content) throws IOException {
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            // Windows：先建空檔、限制權限，成功後才寫入內容
            Files.createFile(file);
            try {
                restrictWindows(file);
            } catch (IOException | RuntimeException denied) {
                Files.deleteIfExists(file);
                throw denied;
            }
        }
        Files.writeString(file, content, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
    }

    /** 移除繼承的權限，只留 SYSTEM、Administrators 和目前的帳號（用 SID，和 Windows 的語言無關）。 */
    private static void restrictWindows(Path file) throws IOException {
        String icacls = Path.of(System.getenv().getOrDefault("SystemRoot", "C:\\Windows"), "System32", "icacls.exe")
                .toString();
        List<String> cmd = new ArrayList<>(List.of(
                icacls,
                file.toAbsolutePath().toString(),
                "/inheritance:r",
                "/grant:r",
                "*S-1-5-18:F",
                "*S-1-5-32-544:F"));
        String user = System.getenv("USERNAME");
        if (user != null && !user.endsWith("$")) { // SYSTEM 服務的 USERNAME 是電腦名稱加 $
            String domain = System.getenv("USERDOMAIN");
            cmd.add((domain == null ? "" : domain + "\\") + user + ":F");
        }
        Process p = new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            if (!p.waitFor(20, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                throw new IOException("Cannot restrict access to " + file);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while restricting access to " + file, e);
        }
    }
}
