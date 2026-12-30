package org.redisson.rx;

import org.junit.jupiter.api.Test;
import org.redisson.api.RBinaryStreamRx;

import java.nio.ByteBuffer;

import static org.assertj.core.api.Assertions.assertThat;

public class RedissonBinaryStreamRxTest extends BaseRxTest {

    @Test
    public void testAsyncReadWrite() {
        RBinaryStreamRx stream = redisson.getBinaryStream("test");

        ByteBuffer bb = ByteBuffer.wrap(new byte[]{1, 2, 3, 4, 5, 6, 7});
        sync(stream.write(bb));

        stream.position(0);
        ByteBuffer b = ByteBuffer.allocate(7);
        sync(stream.read(b));

        b.flip();
        assertThat(b).isEqualByComparingTo(bb);
    }

    @Test
    public void testWriteSameBufferToSeveralStreams() {
        ByteBuffer bb = ByteBuffer.wrap(new byte[]{1, 2, 3, 4, 5, 6, 7});

        for (String name : new String[]{"test1", "test2", "test3"}) {
            RBinaryStreamRx stream = redisson.getBinaryStream(name);
            assertThat(sync(stream.write(bb))).isEqualTo(7);
            assertThat(bb.remaining()).isEqualTo(7);

            stream.position(0);
            ByteBuffer b = ByteBuffer.allocate(7);
            assertThat(sync(stream.read(b))).isEqualTo(7);

            b.flip();
            assertThat(b).isEqualByComparingTo(bb);
        }
    }

}
