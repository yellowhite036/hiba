package org.gslab.mService.distributor;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GetFileDistributorTest {

    @Test
    @DisplayName("broker 自己的檔案：只看 files/ 底下的檔名，不接受子目錄、.. 或不存在的檔案")
    void brokerOwnFile() {
        assertThat(getFileDistributor.isBrokerOwnFile(null)).isFalse();
        assertThat(getFileDistributor.isBrokerOwnFile("")).isFalse();
        assertThat(getFileDistributor.isBrokerOwnFile("..")).isFalse();
        assertThat(getFileDistributor.isBrokerOwnFile("../env.json")).isFalse();
        assertThat(getFileDistributor.isBrokerOwnFile("sub/x.csv")).isFalse();
        assertThat(getFileDistributor.isBrokerOwnFile("..\\env.json")).isFalse();
        assertThat(getFileDistributor.isBrokerOwnFile("no-such-file-" + System.nanoTime() + ".csv")).isFalse();
    }
}
