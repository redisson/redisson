package org.redisson;

import org.junit.jupiter.api.Test;
import org.redisson.api.RBinaryStreamReactive;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import java.nio.ByteBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author Nikita Koksharov
 */
public class RedissonBinaryStreamReactiveTest extends BaseReactiveTest {

    @Test
    public void testAsyncReadWrite() {
        RBinaryStreamReactive stream = redisson.getBinaryStream("test");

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
            RBinaryStreamReactive stream = redisson.getBinaryStream(name);
            assertThat(sync(stream.write(bb))).isEqualTo(7);
            assertThat(bb.remaining()).isEqualTo(7);

            stream.position(0);
            ByteBuffer b = ByteBuffer.allocate(7);
            assertThat(sync(stream.read(b))).isEqualTo(7);

            b.flip();
            assertThat(b).isEqualByComparingTo(bb);
        }
    }

    @Test
    public void testWriteSameBufferInParallel() {
        ByteBuffer bb = ByteBuffer.wrap(new byte[]{1, 2, 3, 4, 5, 6, 7});

        RBinaryStreamReactive stream1 = redisson.getBinaryStream("test1");
        RBinaryStreamReactive stream2 = redisson.getBinaryStream("test2");
        Tuple2<Integer, Integer> res = sync(Mono.zip(stream1.write(bb), stream2.write(bb)));
        assertThat(res.getT1()).isEqualTo(7);
        assertThat(res.getT2()).isEqualTo(7);
        assertThat(bb.remaining()).isEqualTo(7);

        for (RBinaryStreamReactive stream : new RBinaryStreamReactive[]{stream1, stream2}) {
            stream.position(0);
            ByteBuffer b = ByteBuffer.allocate(7);
            assertThat(sync(stream.read(b))).isEqualTo(7);

            b.flip();
            assertThat(b).isEqualByComparingTo(bb);
        }
    }

}
