/**
 * Copyright (c) 2013-2026 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson;

import io.netty.buffer.ByteBuf;
import org.redisson.api.RFuture;
import org.redisson.api.RVectorSet;
import org.redisson.api.vector.*;
import org.redisson.client.codec.DoubleCodec;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.client.protocol.ScoreAttributesEntry;
import org.redisson.client.protocol.ScoredEntry;
import org.redisson.codec.JsonCodec;
import org.redisson.codec.TypedJsonJacksonCodec;
import org.redisson.command.CommandAsyncExecutor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.stream.Stream;

/**
 *
 * @author Nikita Koksharov
 *
 */
public final class RedissonVectorSet extends RedissonExpirable implements RVectorSet {

    public RedissonVectorSet(CommandAsyncExecutor commandExecutor, String name) {
        super(commandExecutor, name);
    }

    @Override
    public boolean add(VectorAddArgs args) {
        return get(addAsync(args));
    }

    public RFuture<Boolean> addAsync(VectorAddArgs vargs) {
        VectorAddParams params = (VectorAddParams) vargs;

        List<Object> args = new ArrayList<>();
        args.add(getRawName());

        if (params.getReduce() != null) {
            args.add("REDUCE");
            args.add(params.getReduce());
        }

        if (params.getVectorBytes() != null) {
            args.add("FP32");
            args.add(params.getVectorBytes());
        } else if (params.getVectorDoubles() != null) {
            args.add("VALUES");
            args.add(params.getVectorDoubles().length);
            Collections.addAll(args, params.getVectorDoubles());
        }

        args.add(params.getElement());

        if (params.isUseCheckAndSet()) {
            args.add("CAS");
        }

        if (params.getQuantizationType() != null) {
            args.add(params.getQuantizationType().name());
        }

        if (params.getEffort() != null) {
            args.add("EF");
            args.add(params.getEffort());
        }

        if (params.getAttributes() != null) {
            args.add("SETATTR");
            try {
                ByteBuf json = params.getAttributesJsonCodec().getEncoder().encode(params.getAttributes());
                args.add(json);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        if (params.getMaxConnections() != null) {
            args.add("M");
            args.add(params.getMaxConnections());
        }

        return commandExecutor.writeAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VADD, args.toArray());
    }

    @Override
    public int size() {
        return get(sizeAsync());
    }

    public RFuture<Integer> sizeAsync() {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VCARD, getRawName());
    }

    @Override
    public int dimensions() {
        return get(dimensionsAsync());
    }

    public RFuture<Integer> dimensionsAsync() {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VDIM, getRawName());
    }

    @Override
    public List<Double> getVector(String element) {
        return get(getVectorAsync(element));
    }

    public RFuture<List<Double>> getVectorAsync(String element) {
        return commandExecutor.readAsync(getRawName(), DoubleCodec.INSTANCE, RedisCommands.VEMB, getRawName(), element);
    }

    @Override
    public List<Object> getRawVector(String element) {
        return get(getRawVectorAsync(element));
    }

    public RFuture<List<Object>> getRawVectorAsync(String element) {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VEMB_RAW, getRawName(), element, "RAW");
    }

    @Override
    public <T> T getAttributes(String element, Class<T> clazz) {
        return get(getAttributesAsync(element, clazz));
    }

    public <T> RFuture<T> getAttributesAsync(String element, Class<T> clazz) {
        return commandExecutor.readAsync(getRawName(), new TypedJsonJacksonCodec(clazz), RedisCommands.VGETATTR, getRawName(), element);
    }

    @Override
    public VectorInfo getInfo() {
        return get(getInfoAsync());
    }

    public RFuture<VectorInfo> getInfoAsync() {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VINFO, getRawName());
    }

    @Override
    public List<String> getNeighbors(String element) {
        return get(getNeighborsAsync(element));
    }

    public RFuture<List<String>> getNeighborsAsync(String element) {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VLINKS, getRawName(), element);
    }

    @Override
    public List<ScoredEntry<String>> getNeighborEntries(String element) {
        return get(getNeighborEntriesAsync(element));
    }

    public RFuture<List<ScoredEntry<String>>> getNeighborEntriesAsync(String element) {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VLINKS_WITHSCORES, getRawName(), element, "WITHSCORES");
    }

    @Override
    public String random() {
        return get(randomAsync());
    }

    public RFuture<String> randomAsync() {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VRANDMEMBER, getRawName());
    }

    @Override
    public List<String> random(int count) {
        return get(randomAsync(count));
    }

    public RFuture<List<String>> randomAsync(int count) {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VRANDMEMBER_MULTI, getRawName(), count);
    }

    @Override
    public boolean remove(String element) {
        return get(removeAsync(element));
    }

    public RFuture<Boolean> removeAsync(String element) {
        return commandExecutor.writeAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VREM, getRawName(), element);
    }

    @Override
    public boolean setAttributes(String element, Object attributes, JsonCodec jsonCodec) {
        return get(setAttributesAsync(element, attributes, jsonCodec));
    }

    @Override
    public RFuture<Boolean> setAttributesAsync(String element, Object attributes, JsonCodec jsonCodec) {
        try {
            ByteBuf json = jsonCodec.getEncoder().encode(attributes);
            return commandExecutor.writeAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VSETATTR, getRawName(), element, json);
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Override
    public List<String> getSimilar(VectorSimilarArgs args) {
        return get(getSimilarAsync(args));
    }

    @Override
    public RFuture<List<String>> getSimilarAsync(VectorSimilarArgs vargs) {
        VectorSimilarParams prms = (VectorSimilarParams) vargs;

        List<Object> args = createArgs(prms, false, false);

        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VSIM, args.toArray());
    }

    @Override
    public List<ScoredEntry<String>> getSimilarEntries(VectorSimilarArgs args) {
        return get(getSimilarEntriesAsync(args));
    }

    @Override
    public RFuture<List<ScoredEntry<String>>> getSimilarEntriesAsync(VectorSimilarArgs vargs) {
        VectorSimilarParams prms = (VectorSimilarParams) vargs;

        List<Object> args = createArgs(prms, true, false);

        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VSIM_WITHSCORES, args.toArray());
    }

    @Override
    public List<ScoreAttributesEntry<String>> getSimilarEntriesWithAttributes(VectorSimilarArgs args) {
        return get(getSimilarEntriesWithAttributesAsync(args));
    }

    @Override
    public RFuture<List<ScoreAttributesEntry<String>>> getSimilarEntriesWithAttributesAsync(VectorSimilarArgs vargs) {
        VectorSimilarParams prms = (VectorSimilarParams) vargs;
        List<Object> args = createArgs(prms, true, true);
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VSIM_WITHSCORESATTRIBS, args.toArray());
    }

    @Override
    public boolean contains(String element) {
        return get(containsAsync(element));
    }

    public RFuture<Boolean> containsAsync(String element) {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VISMEMBER, getRawName(), element);
    }

    @Override
    public List<String> range(String startElement, String endElement) {
        return get(rangeAsync(startElement, endElement));
    }

    public RFuture<List<String>> rangeAsync(String startElement, String endElement) {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VRANGE, getRawName(),
                rangeBound(startElement), rangeBound(endElement));
    }

    @Override
    public List<String> range(String startElement, String endElement, int count) {
        return get(rangeAsync(startElement, endElement, count));
    }

    public RFuture<List<String>> rangeAsync(String startElement, String endElement, int count) {
        return commandExecutor.readAsync(getRawName(), StringCodec.INSTANCE, RedisCommands.VRANGE, getRawName(),
                rangeBound(startElement), rangeBound(endElement), count);
    }

    private static String rangeBound(String element) {
        if (element == null) {
            throw new IllegalArgumentException("range bound can't be null");
        }
        if ("-".equals(element) || "+".equals(element)
                || element.startsWith("[") || element.startsWith("(")) {
            return element;
        }
        return "[" + element;
    }

    @Override
    public Iterator<String> iterator() {
        return new Iterator<String>() {

            private final int batchSize = 10;

            private List<String> buffer;
            private int bufferIndex;
            private String lastElement;
            private boolean finished;

            private void fetch() {
                String start;
                if (lastElement == null) {
                    start = "-";
                } else {
                    start = "(" + lastElement;
                }
                buffer = range(start, "+", batchSize);
                bufferIndex = 0;
                if (buffer.isEmpty()) {
                    finished = true;
                    return;
                }
                lastElement = buffer.get(buffer.size() - 1);
                if (buffer.size() < batchSize) {
                    finished = true;
                }
            }

            @Override
            public boolean hasNext() {
                if (buffer != null && bufferIndex < buffer.size()) {
                    return true;
                }
                if (finished) {
                    return false;
                }
                fetch();
                return buffer != null && bufferIndex < buffer.size();
            }

            @Override
            public String next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                return buffer.get(bufferIndex++);
            }
        };
    }

    @Override
    public Stream<String> stream() {
        return toStream(iterator());
    }

    private List<Object> createArgs(VectorSimilarParams prms, boolean withscores, boolean withattribs) {
        List<Object> args = new ArrayList<>();
        args.add(getRawName());

        if (prms.getElement() != null) {
            args.add("ELE");
            args.add(prms.getElement());
        } else if (prms.getVectorBytes() != null) {
            args.add("FP32");
            args.add(prms.getVectorBytes());
        } else if (prms.getVectorDoubles() != null) {
            args.add("VALUES");
            args.add(prms.getVectorDoubles().length);
            args.addAll(Arrays.asList(prms.getVectorDoubles()));
        }

        if (withscores) {
            args.add("WITHSCORES");
        }

        if (withattribs) {
            args.add("WITHATTRIBS");
        }

        if (prms.getCount() != null) {
            args.add("COUNT");
            args.add(prms.getCount());
        }

        if (prms.getEpsilon() != null) {
            args.add("EPSILON");
            args.add(prms.getEpsilon());
        }

        if (prms.getEffort() != null) {
            args.add("EF");
            args.add(prms.getEffort());
        }

        if (prms.getFilter() != null) {
            args.add("FILTER");
            args.add(prms.getFilter());
        }

        if (prms.getFilterEffort() != null) {
            args.add("FILTER-EF");
            args.add(prms.getFilterEffort());
        }

        if (prms.isUseLinearScan()) {
            args.add("TRUTH");
        }

        if (prms.isUseMainThread()) {
            args.add("NOTHREAD");
        }

        return args;
    }
}
