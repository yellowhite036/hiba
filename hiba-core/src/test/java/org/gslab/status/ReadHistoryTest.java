package org.gslab.status;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReadHistoryTest {

    @TempDir
    Path dir;

    private void write(String name, JSONObject body) throws IOException {
        Files.writeString(dir.resolve(name), body.toString(), StandardCharsets.UTF_8);
    }

    static JSONObject response(String fileName, boolean ok, JSONObject verification) {
        JSONObject t = new JSONObject()
                .put("fileName", fileName)
                .put("sourceNode", "NewNode-141")
                .put("transferred", ok)
                .put("targetPath", "receiveFile/getFile_x/NewNode-141")
                .put("fileHash", "abc")
                .put("fileMetadata", new JSONObject().put("fileSize", 73).put("uploader", "42BD"));
        if (verification != null) {
            t.put("verification", verification);
        }
        return new JSONObject()
                .put("serviceName", "getFile")
                .put("fileName", fileName)
                .put("transferred", ok)
                .put("taskCompletionTime", 1797856067895L)
                .put("taskExecutionTime", 1.233)
                .put("requestTimeStamp", 1797856066662L)
                .put("transfers", new JSONArray().put(t));
    }

    @Test
    @DisplayName("檔名的毫秒沒有補零，排序時要補成三位數")
    void sortKey() {
        assertThat(ReadHistory.sortKey("getFile_2026-12-21_20-27-47_5.json"))
                .isLessThan(ReadHistory.sortKey("getFile_2026-12-21_20-27-47_368.json"));
        assertThat(ReadHistory.sortKey("getFile_2026-12-21_20-27-47_999.json"))
                .isLessThan(ReadHistory.sortKey("getFile_2026-12-21_20-27-48_1.json"));
    }

    @Test
    @DisplayName("取最近的幾筆，新的在前；整理出來源、存放位置、雜湊和驗證結果")
    void listNewestFirst() throws IOException {
        JSONObject v = new JSONObject().put("verified", true).put("result", "VERIFIED");
        write("getFile_2026-12-21_20-27-47_5.json", response("old.txt", true, null));
        write("getFile_2026-12-21_20-27-47_368.json", response("new.txt", true, v));
        write("BlockchainFileProtect_2026-12-21_20-30-00_1.json", new JSONObject()); // 不是讀檔，不列
        write("getFile_2026-12-21_20-27-46_1.json", response("older.txt", false, null));

        JSONObject out = ReadHistory.list(dir.toFile(), 2);

        assertThat(out.getInt("total")).isEqualTo(3);
        JSONArray reads = out.getJSONArray("reads");
        assertThat(reads.length()).isEqualTo(2);
        JSONObject first = reads.getJSONObject(0);
        assertThat(first.getString("fileName")).isEqualTo("new.txt");
        assertThat(first.getBoolean("success")).isTrue();
        assertThat(first.getInt("verifiedCount")).isEqualTo(1);
        JSONObject f = first.getJSONArray("files").getJSONObject(0);
        assertThat(f.getString("sourceNode")).isEqualTo("NewNode-141");
        assertThat(f.getString("localPath")).isEqualTo("receiveFile/getFile_x/NewNode-141/new.txt");
        assertThat(f.getLong("fileSize")).isEqualTo(73);
        assertThat(f.getJSONObject("verification").getString("result")).isEqualTo("VERIFIED");
        // 舊紀錄沒有驗證結果
        assertThat(reads.getJSONObject(1).has("verifiedCount")).isFalse();
        assertThat(reads.getJSONObject(1).getJSONArray("files").getJSONObject(0).has("verification")).isFalse();
    }

    @Test
    @DisplayName("失敗的讀檔帶出錯誤訊息；壞掉的檔案不會讓整份清單失敗")
    void failuresAndBrokenFiles() throws IOException {
        write("getFile_2026-12-21_20-00-00_1.json", new JSONObject()
                .put("serviceName", "getFile")
                .put("result", new JSONObject()
                        .put("transferred", false)
                        .put("errorMessage", "No file was transferred")));
        Files.writeString(dir.resolve("getFile_2026-12-21_20-00-01_1.json"), "{not json", StandardCharsets.UTF_8);

        JSONArray reads = ReadHistory.list(dir.toFile(), 10).getJSONArray("reads");

        assertThat(reads.length()).isEqualTo(2);
        assertThat(reads.getJSONObject(0).has("error")).isTrue(); // 壞掉的那筆
        JSONObject failed = reads.getJSONObject(1);
        assertThat(failed.getBoolean("success")).isFalse();
        assertThat(failed.getString("error")).isEqualTo("No file was transferred");
    }

    @Test
    @DisplayName("本機讀取：檔案資訊在最外層；沒有開始時間時不顯示估計的 30 秒")
    void localReadAndEstimatedTime() {
        JSONObject local = ReadHistory.summarize("r", new JSONObject()
                .put("transferred", true)
                .put("localFile", true)
                .put("fileName", "besu_test.txt")
                .put("filePath", "files/besu_test.txt")
                .put("fileHash", "4e42")
                .put("fileSize", 43)
                .put("exeTime", 0.072)
                .put("taskExecutionTime", 30.001));
        assertThat(local.getBoolean("local")).isTrue();
        assertThat(local.getDouble("seconds")).isEqualTo(0.072);
        JSONObject f = local.getJSONArray("files").getJSONObject(0);
        assertThat(f.getString("localPath")).isEqualTo("files/besu_test.txt");
        assertThat(f.getLong("fileSize")).isEqualTo(43);

        JSONObject failed = ReadHistory.summarize("r", new JSONObject()
                .put("success", false)
                .put("fileName", "nope.txt")
                .put("errorMessage", "Registration with broker failed")
                .put("taskExecutionTime", 30));
        assertThat(failed.has("seconds")).isFalse();
        assertThat(failed.getString("fileName")).isEqualTo("nope.txt");
        assertThat(ReadHistory.summarize("r", response("a.txt", true, null)).getDouble("seconds")).isEqualTo(1.233);
    }

    @Test
    @DisplayName("沒有結果目錄時回空清單")
    void missingDir() {
        JSONObject out = ReadHistory.list(new File(dir.toFile(), "nope"), 10);
        assertThat(out.getInt("total")).isZero();
        assertThat(out.getJSONArray("reads").length()).isZero();
    }
}
