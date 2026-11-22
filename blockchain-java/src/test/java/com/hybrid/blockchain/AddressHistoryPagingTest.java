package com.hybrid.blockchain;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** [HC-158] Address history pages follow each other, newest first, until the last page. */
class AddressHistoryPagingTest {

    @Test
    void pagesFollowEachOther() throws Exception {
        Path dir = Files.createTempDirectory("addr-paging-");
        Storage s = new Storage(dir.toString(), HexUtils.decode("00112233445566778899001122334455"));
        try {
            String a = "hb" + "58".repeat(20);
            // txids starting with a letter and a digit (the old cursor broke on both)
            String[] ids = {"aa01", "1b02", "cc03", "2d04", "ee05"};
            for (int i = 0; i < ids.length; i++) s.indexAddressTx(a, ids[i], 1_000 + i);
            s.indexAddressTx("hb" + "59".repeat(20), "zz99", 5_000);   // another address

            List<String> seen = new ArrayList<>();
            String cursor = null;
            int pages = 0;
            do {
                Storage.AddressPage p = s.getAddressTransactionPage(a, 2, cursor);
                seen.addAll(p.txids);
                cursor = p.nextCursor;
                pages++;
            } while (cursor != null && pages < 10);
            assertThat(seen).containsExactly("ee05", "2d04", "cc03", "1b02", "aa01");
            assertThat(pages).isEqualTo(3);
        } finally {
            s.close();
        }
    }
}
