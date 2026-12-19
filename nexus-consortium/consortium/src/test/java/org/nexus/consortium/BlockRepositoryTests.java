package org.nexus.consortium;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.nexus.common.Block;
import org.nexus.common.Header;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import org.nexus.consortium.service.BlockRepositoryService;
import org.nexus.util.BigEndian;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.nexus.consortium.TestUtils.BYTES;
import static org.nexus.consortium.TestUtils.getBlock;

@ExtendWith(SpringExtension.class)
@SpringBootTest(classes = Start.class)
// use SPRING_CONFIG_LOCATION environment to locate spring config
// for example: SPRING_CONFIG_LOCATION=classpath:\application.yml,some-path\custom-config.yml
// set consensus.name = 'none' to run this test class
public class BlockRepositoryTests {
    @Autowired
    private BlockRepositoryService blockStore;

    private void assertHeader(Header header) {
        // assert → JUnit assertEquals：默认 assert 无详情且依赖 -ea，改进为可诊断断言
        assertEquals(1, header.getVersion());
        assertArrayEquals(BigEndian.encodeInt64(header.getHeight()), header.getHash().getBytes());
        assertArrayEquals(header.getHeight() == 0 ? BYTES : BigEndian.encodeInt64(header.getHeight() - 1),
                header.getHashPrev().getBytes());
        assertArrayEquals(BYTES, header.getMerkleRoot().getBytes());
        assertArrayEquals(BYTES, header.getPayload().getBytes());
    }

    private void assertBody(Block block) {
        for (int i = 0; i < block.getBody().size(); i++) {
            assert new String(block.getBody().get(i).getHash().getBytes()).equals(block.getHeight() + "" + i);
        }
    }

    private void assertBlock(Block block) {
        assertHeader(block.getHeader());
        assertBody(block);
    }

    @BeforeEach
    public void saveBlocks() {
        // 修复：guard 哨兵用测试数据高度 9——genesis(高度 0) 由上下文 saveGenesis
        // 总是存在，原 guard(getBlockByHeight(0)) 误判跳过保存，表仅剩 genesis
        if (blockStore.getBlockByHeight(9).isPresent()){
            return;
        }
        for (int i = 0; i < 10; i++) {
            blockStore.writeBlock(getBlock(i));
        }
    }


    @Test
    public void testGetBestBlock() {
        Block best = blockStore.getBestBlock();
        assert best.getHeight() == 9;
        assert best.getBody().size() == 3;
        assertBlock(best);
    }

    @Test
    public void testGetBestHeader() {
        Header best = blockStore.getBestHeader();
        assertEquals(9L, best.getHeight());
        assertHeader(best);
    }

    @Test
    public void testGetHeader() {
        assert blockStore.getHeader(BigEndian.encodeInt64(5)).isPresent();
        assert !blockStore.getHeader(BigEndian.encodeInt64(-1)).isPresent();
    }

    @Test
    public void testGetBlock() {
        assert blockStore.getBlock(BigEndian.encodeInt64(5)).isPresent();
        assert !blockStore.getBlock(BigEndian.encodeInt64(-1)).isPresent();
    }

    @Test
    public void testGetHeaders() {
        assert blockStore.getHeaders(0, 10).size() == 10;
        assert blockStore.getHeaders(0, 0).size() == 0;
        assert blockStore.getHeaders(0, -1).size() == 10;
    }

    @Test
    public void testGetBlocks() {
        List<Block> blocks = blockStore.getBlocks(0, 10);
        assert blocks.size() == 10;
        assert blockStore.getBlocks(0, 0).size() == 0;
        assert blockStore.getBlocks(0, -1).size() == 10;
        blocks.forEach(this::assertBlock);
    }

    @Test
    public void testGetHeadersBetween() {
        List<Header> headers = blockStore.getHeadersBetween(0, 9);
        assert headers.size() == 10;
        headers.forEach(this::assertHeader);
        assert blockStore.getHeadersBetween(0, 0).size() == 1;
        assert blockStore.getHeadersBetween(0, -1).size() == 0;
        assert blockStore.getHeadersBetween(0, 9, 0).size() == 0;
        assert blockStore.getHeadersBetween(0, 9, -1).size() == 10;
        assert blockStore.getHeadersBetween(0, 9, 10).size() == 10;
    }

    @Test
    public void testGetBlocksBetween() {
        List<Block> blocks = blockStore.getBlocksBetween(0, 9);
        assert blocks.size() == 10;
        blocks.forEach(this::assertBlock);
        assert blockStore.getBlocksBetween(0, 0).size() == 1;
        assert blockStore.getBlocksBetween(0, -1).size() == 0;
        assert blockStore.getBlocksBetween(0, 9, 0).size() == 0;
        assert blockStore.getBlocksBetween(0, 9, -1).size() == 10;
        assert blockStore.getBlocksBetween(0, 9, 10).size() == 10;
        assert blockStore.getBlocksBetween(0, 9, 1).get(0).getHeight() == 0;
    }

    @Test
    public void testGetHeadersBetweenDesc() {
        List<Header> headers = blockStore.getHeadersBetweenDescend(0, 9, 1);
        assert headers.size() == 1;
        assert headers.get(0).getHeight() == 9;
    }

    @Test
    public void testGetBlocksBetweenDesc() {
        List<Block> blocks = blockStore.getBlocksBetweenDescend(0, 9, 1);
        assert blocks.size() == 1;
        assert blocks.get(0).getHeight() == 9;
    }

    @Test
    public void testGetHeaderByHeight() {
        Optional<Header> header = blockStore.getHeaderByHeight(0);
        assert header.isPresent();
        assertHeader(header.get());
        header = blockStore.getHeaderByHeight(9);
        assert header.isPresent();
        assertHeader(header.get());
        assert !blockStore.getHeaderByHeight(-1).isPresent();
    }

    @Test
    public void testGetBlockByHeight() {
        Optional<Block> block = blockStore.getBlockByHeight(0);
        assert block.isPresent();
        assertBlock(block.get());
        block = blockStore.getBlockByHeight(9);
        assert block.isPresent();
        assertBlock(block.get());
        assert !blockStore.getBlockByHeight(-1).isPresent();
    }

    @Test
    public void testAncestorHeaderQueries() {
        Optional<Header> ancestor = blockStore.getAncestorHeader(BigEndian.encodeInt64(9), 0);
        assert ancestor.isPresent();
        assert ancestor.get().getHeight() == 0;
        assertHeader(ancestor.get());
        assert !blockStore.getAncestorHeader(BigEndian.encodeInt64(9), -1).isPresent();
        assert blockStore.getAncestorHeaders(BigEndian.encodeInt64(9), 10).size() == 10;
        assert blockStore.getAncestorHeaders(BigEndian.encodeInt64(9), 0).size() == 0;
        assert blockStore.getAncestorHeaders(BigEndian.encodeInt64(9), -1).size() == 10;
    }

    @Test
    public void testAncestorBlockQueries() {
        Optional<Block> ancestor = blockStore.getAncestorBlock(BigEndian.encodeInt64(9), 0);
        assert ancestor.isPresent();
        assert ancestor.get().getHeight() == 0;
        assertBlock(ancestor.get());
        assert !blockStore.getAncestorBlock(BigEndian.encodeInt64(9), -1).isPresent();
        assert blockStore.getAncestorBlocks(BigEndian.encodeInt64(9), 10).size() == 10;
        assert blockStore.getAncestorBlocks(BigEndian.encodeInt64(9), 0).size() == 0;
        assert blockStore.getAncestorBlocks(BigEndian.encodeInt64(9), -1).size() == 10;
    }

    @Test
    public void testGetByID(){
        assert blockStore.hasBlock(BigEndian.encodeInt64(0));
        assert blockStore.hasBlock(BigEndian.encodeInt64(9));
        assert !blockStore.hasBlock(BigEndian.encodeInt64(-1));
    }
}
