package org.gslab.sdns;

import static org.assertj.core.api.Assertions.assertThat;

import org.gslab.model.response.FileOperationResult;
import org.gslab.model.response.UnifiedError;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** getFile 流程跑完、卻沒有任何檔案送到時，不能回 success:true（以前在根 broker 本機送會這樣） */
class GetFileResultTest {

    private static FileOperationResult files(boolean... ok) {
        FileOperationResult.Builder b = FileOperationResult.builder();
        for (boolean s : ok) {
            b.addFile(FileOperationResult.FileInfo.builder().fileName("wallet_test.txt").success(s).build());
        }
        return b.build();
    }

    @Test
    @DisplayName("getFile 沒有任何檔案送到 → 錯誤；有一個送到 → 成功")
    void getFileNeedsAtLeastOneFile() {
        UnifiedError failed = HttpRequestHandler.noFileTransferred("getFile", files(false));
        assertThat(failed).isNotNull();
        assertThat(failed.getCode()).isEqualTo(UnifiedError.ErrorCode.TRANSFER_FAILED);
        assertThat(failed.getMessage()).contains("1 file(s) failed");

        assertThat(HttpRequestHandler.noFileTransferred("getFile", files())).isNotNull(); // 沒找到任何檔案
        assertThat(HttpRequestHandler.noFileTransferred("getFile", files(false, true))).isNull();
    }

    @Test
    @DisplayName("其他服務不受影響")
    void otherServicesUnchanged() {
        assertThat(HttpRequestHandler.noFileTransferred("BlockchainFileProtect", files(false))).isNull();
        assertThat(HttpRequestHandler.noFileTransferred("NTP", files())).isNull();
    }
}
