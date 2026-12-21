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
/**
 * Copyright 2012 Sam Pullara
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 * 
 */
package org.redisson.client.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ReplayingDecoder;
import org.redisson.client.*;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.*;
import org.redisson.client.protocol.decoder.MultiDecoder;
import org.redisson.client.protocol.decoder.ObjectListReplayDecoder;
import org.redisson.misc.LogHelper;
import org.redisson.misc.RedisURI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;

/**
 * Redis protocol command decoder
 *
 * @author Nikita Koksharov
 *
 */
public class CommandDecoder extends ReplayingDecoder<State> {
    
    final Logger log = LoggerFactory.getLogger(getClass());

    private static final char CR = '\r';
    private static final char LF = '\n';
    private static final char ZERO = '0';

    private static final RedisCommand<List<Object>> PUSH = new RedisCommand<>("PUSH", new ObjectListReplayDecoder<>());
    
    final String scheme;

    // Each connection has its own decoder, while State is reset after every batch.
    private boolean replyOffWarningLogged;

    public CommandDecoder(String scheme) {
        this.scheme = scheme;
    }

    protected QueueCommandHolder getCommand(ChannelHandlerContext ctx) {
        Queue<QueueCommandHolder> queue = ctx.channel().attr(CommandsQueue.COMMANDS_QUEUE).get();
        return queue.peek();
    }

    @Override
    protected final void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
        if (isPushMessage(in)) {
            decodePush(ctx.channel(), in);
            return;
        }

        QueueCommandHolder holder = getCommand(ctx);
        QueueCommand data = null;
        if (holder != null) {
            data = holder.getCommand();
        }

        if (state() == null) {
            state(new State());
        }
        
        if (data == null) {
            while (in.writerIndex() > in.readerIndex()) {
                // leave it to the next call, which decodes it as a push
                if (isPushMessage(in)) {
                    return;
                }
                int endIndex = skipCommand(in);

                try {
                    decode(ctx, in, null, 0, state());
                } catch (Exception e) {
                    in.readerIndex(endIndex);
                    throw e;
                }
            }
        } else {
            if (holder.getChannelPromise().isDone() && !holder.getChannelPromise().isSuccess()) {
                sendNext(ctx.channel());
                // throw REPLAY error
                in.indexOf(Integer.MAX_VALUE/2, Integer.MAX_VALUE, (byte) 0);
                return;
            }

            int endIndex;
            if (data instanceof CommandsData) {
                endIndex = skipBatchCommand(in, (CommandsData) data);
            } else {
                endIndex = skipCommand(in);
            }
            if (data.isExecuted()) {
                if (data instanceof CommandsData) {
                    while (in.readerIndex() < endIndex) {
                        if (isPushMessage(in)) {
                            decodePush(ctx.channel(), in);
                        } else {
                            skipDecode(in);
                        }
                    }
                } else {
                    in.readerIndex(endIndex);
                }
                sendNext(ctx.channel());
                return;
            }

            decode(ctx, in, data, endIndex, state());
        }
    }

    private int skipBatchCommand(ByteBuf in, CommandsData data) throws IOException {
        boolean repliesOff = isResultSkipped(in, data);

        in.markReaderIndex();
        // The same walk as in decodeCommandBatch(), so that both read the same replies.
        for (int i = 0; i < data.getCommands().size(); i = nextReplyIndex(data, repliesOff, i)) {
            // push messages between the replies aren't replies of the batch
            skipPushMessages(in);
            skipDecode(in);
        }
        int endIndex = in.readerIndex();
        in.resetReaderIndex();
        return endIndex;
    }

    /**
     * Returns the index of the command that receives the reply after the reply of command i,
     * or the number of commands if no reply follows.
     */
    private int nextReplyIndex(CommandsData batch, boolean repliesOff, int i) {
        int size = batch.getCommands().size();
        if (!repliesOff) {
            return i + 1;
        }
        int offIndex = indexOfReplyOff(batch.getCommands());
        if (i < offIndex) {
            // ASKING is sent before CLIENT REPLY OFF and has its own reply.
            return i + 1;
        }
        // With replies off Redis answers CLIENT REPLY ON only, and CLIENT REPLY OFF takes that reply.
        if (batch.isQueued() && i == offIndex) {
            // CLIENT REPLY OFF is queued before EXEC and has its own QUEUED reply.
            return i + 1;
        }
        if (batch.isSyncSlaves() && i != size - 1) {
            // WAIT or WAITAOF is the last command and is sent after CLIENT REPLY ON.
            return size - 1;
        }
        return size;
    }

    private boolean isResultSkipped(ByteBuf in, CommandsData data) throws IOException {
        if (!data.isSkipResult()) {
            return false;
        }
        // Only CLIENT REPLY OFF in this request turns the replies off. A batch that is sent again
        // leaves out the commands that are done, CLIENT REPLY OFF among them: Redis then answers
        // every command, whatever the first reply is.
        int offIndex = indexOfReplyOff(data.getCommands());
        if (offIndex == -1) {
            return false;
        }

        int startIndex = in.readerIndex();
        try {
            for (int i = 0; i < offIndex; i++) {
                skipDecode(in); // the reply of ASKING, which is sent before CLIENT REPLY OFF
            }
            // a push message after the reply of ASKING; decode() has taken those before the first reply
            skipPushMessages(in);
            // A rejected CLIENT REPLY OFF leaves replies enabled for every command.
            if (in.getByte(in.readerIndex()) == '-') {
                return false;
            }
            if (!data.isQueued()) {
                return true;
            }

            skipDecode(in); // CLIENT REPLY OFF's QUEUED reply
            skipPushMessages(in);
            if (in.readByte() != '*') {
                return false; // EXEC failed without executing CLIENT REPLY OFF.
            }
            // A null EXEC reply means the transaction was aborted without executing OFF.
            return readLong(in) > 0;
        } finally {
            in.readerIndex(startIndex);
        }
    }

    /**
     * Returns whether the next message is a RESP3 push message that this decoder handles apart from replies.
     *
     * @param in buffer
     * @return <code>true</code> if the next message is a push message
     */
    protected boolean isPushMessage(ByteBuf in) {
        return in.writerIndex() > in.readerIndex()
                && in.getByte(in.readerIndex()) == '>';
    }

    private void skipPushMessages(ByteBuf in) throws IOException {
        while (isPushMessage(in)) {
            skipDecode(in);
        }
    }

    private void decodePush(Channel channel, ByteBuf in) throws Exception {
        int endIndex = skipCommand(in);
        CompletableFuture<List<Object>> promise = new CompletableFuture<>();
        CommandData<List<Object>, List<Object>> push = new CommandData<>(promise, StringCodec.INSTANCE, PUSH, new Object[0]);
        try {
            decode(in, (CommandData<Object, Object>) (QueueCommand) push, null, channel, false, null, 0, new State());
        } catch (Exception e) {
            in.readerIndex(endIndex);
            log.error("Unable to decode push message. channel: {}", channel, e);
            return;
        }
        if (!push.isSuccess()) {
            log.error("Unable to decode push message. channel: {}", channel, push.cause());
            return;
        }

        List<Object> parts = promise.getNow(null);
        if (log.isTraceEnabled()) {
            log.trace("push message: {}, channel: {}", parts, channel);
        }

        RedisConnection connection = RedisConnection.getFrom(channel);
        MaintenanceEvent event = MaintenanceEvent.parse(parts);
        if (event == null || connection == null) {
            log.debug("Push message ignored: {}, channel: {}", parts, channel);
            return;
        }
        connection.getRedisClient().onMaintenanceEvent(event);
    }

    private void decode(ChannelHandlerContext ctx, ByteBuf in, QueueCommand data, int endIndex, State state) throws Exception {
        if (log.isTraceEnabled()) {
            log.trace("reply: {}, channel: {}, command: {}", in.toString(0, in.writerIndex(), StandardCharsets.UTF_8), ctx.channel(), data);
        }

        decodeCommand(ctx.channel(), in, data, endIndex, state);
    }

    protected void sendNext(Channel channel, QueueCommand data) {
        if (data == null || data.isExecuted()) {
            sendNext(channel);
        }
    }
    
    protected int skipCommand(ByteBuf in) throws Exception {
        in.markReaderIndex();
        skipDecode(in);
        int res = in.readerIndex();
        in.resetReaderIndex();
        return res;
    }
    
    protected void skipDecode(ByteBuf in) throws IOException{
        int code = in.readByte();
        if (code == '_') {
            in.skipBytes(2);
        } else if (code == '+' || code == '-' || code == ':' || code == ',' || code == '#') {
            skipString(in);
        } else if (code == '$' || code == '=') {
            skipBytes(in);
        } else if (code == '*' || code == '>' || code == '~' || code == '%') {
            long size = readLong(in);
            if (code == '%') {
                // a map has a key and a value for each entry
                size *= 2;
            }
            for (long i = 0; i < size; i++) {
                skipDecode(in);
            }
        }
    }

    private void skipBytes(ByteBuf in) {
        int size = readSize(in);
        if (size == -1) {
            return;
        }
        in.skipBytes(size + 2);
    }
    
    private void skipString(ByteBuf in) {
        int len = in.bytesBefore((byte) CR);
        in.skipBytes(len + 2);
    }
    
    protected void decodeCommand(Channel channel, ByteBuf in, QueueCommand data, int endIndex, State state) throws Exception {
        if (data instanceof CommandData) {
            CommandData<Object, Object> cmd = (CommandData<Object, Object>) data;
            try {
                decode(in, cmd, null, channel, false, null, 0, state);
                sendNext(channel, data);
            } catch (Exception e) {
                log.error("Unable to decode data. channel: {}, reply: {}, command: {}", channel, LogHelper.toString(in), LogHelper.toString(data), e);
                in.readerIndex(endIndex);
                sendNext(channel);
                cmd.tryFailure(e);
                throw e;
            }
        } else if (data instanceof CommandsData) {
            CommandsData commands = (CommandsData) data;
            try {
                decodeCommandBatch(channel, in, commands);
            } catch (Exception e) {
                in.readerIndex(endIndex);
                sendNext(channel);
                commands.getPromise().completeExceptionally(e);
                throw e;
            }
        } else {
            try {
                while (in.writerIndex() > in.readerIndex() && !isPushMessage(in)) {
                    decode(in, null, null, channel, false, null, 0, state);
                }
                sendNext(channel);
            } catch (Exception e) {
                log.error("Unable to decode data. channel: {}, reply: {}", channel, LogHelper.toString(in), e);
                sendNext(channel);
                throw e;
            }
        }
    }

    protected void sendNext(Channel channel) {
        Queue<QueueCommandHolder> queue = channel.attr(CommandsQueue.COMMANDS_QUEUE).get();
        queue.poll();
        state(null);
    }

    private void decodeCommandBatch(Channel channel, ByteBuf in, CommandsData commandBatch) throws Exception {
        List<CommandData<?, ?>> commands = commandBatch.getCommands();
        boolean repliesOff = isResultSkipped(in, commandBatch);
        // Reply suppression was asked for, but Redis answers every command:
        // CLIENT REPLY OFF was refused, or its transaction was not executed.
        boolean repliesKept = commandBatch.isSkipResult() && !repliesOff;

        Throwable error = null;
        Throwable replyOffError = null;
        // skipBatchCommand() waited for every reply of the batch, so one pass reads them all.
        for (int i = 0; i < commands.size(); i = nextReplyIndex(commandBatch, repliesOff, i)) {
            CommandData<Object, Object> commandData = null;

            // A push message between two replies of the batch answers no command
            while (isPushMessage(in)) {
                decodePush(channel, in);
            }

            int endIndex = skipCommand(in);
            try {
                
                RedisCommand<?> cmd = commands.get(i).getCommand();
                if (repliesKept && RedisCommands.CLIENT_REPLY.equals(cmd)) {
                    // Suppression is an optimization. Its rejection must not fail writes that Redis executed.
                    if (i == indexOfReplyOff(commands) && in.getByte(in.readerIndex()) == '-') {
                        in.readByte();
                        String reason = readString(in, StandardCharsets.US_ASCII);
                        replyOffError = new RedisException(reason);
                        if (!replyOffWarningLogged) {
                            replyOffWarningLogged = true;
                            // readString() stops at the first CR, so only a bare LF can break the log line.
                            log.warn("CLIENT REPLY OFF was refused; batch reply suppression is disabled. channel: {}, reason: {}",
                                    channel, reason.replace('\n', '_'));
                        }
                    }
                    in.readerIndex(endIndex);
                    commands.get(i).getPromise().complete(null);
                    continue;
                }
                boolean exec = RedisCommands.EXEC.getName().equals(cmd.getName());
                boolean skipConvertor = commandBatch.isQueued();
                List<CommandData<?, ?>> commandsData = null;
                if (!commandBatch.isAtomic()
                        || exec
                        || RedisCommands.WAIT.getName().equals(cmd.getName())
                        || RedisCommands.WAITAOF.getName().equals(cmd.getName())) {
                    commandData = (CommandData<Object, Object>) commands.get(i);
                    if (exec) {
                        skipConvertor = false;
                        // The EXEC reply has one element for each command after MULTI. A transaction queued
                        // in Redis got its MULTI in an earlier request and keeps its commands in the attached list.
                        commandsData = commandBatch.getAttachedCommands();
                        if (commandsData == null) {
                            commandsData = commands;
                        }
                        commandsData = commandsData.subList(indexOfMulti(commandsData) + 1, commandsData.size());
                    }
                }

                State replyState = new State();
                if (exec && commandBatch.isQueued()) {
                    replyState.setReplyOffError(replyOffError);
                }
                decode(in, commandData, null, channel, skipConvertor, commandsData, 0, replyState);

                if (exec && commandData.getPromise().isDone() && !commandData.getPromise().isCompletedExceptionally()) {
                    // Only a transaction that was sent in this batch has its MULTI here.
                    int multiIndex = indexOfMulti(commands);
                    if (multiIndex != -1) {
                        Iterator<Object> results = ((List<Object>) commandData.getPromise().getNow(null)).iterator();
                        for (int k = multiIndex + 1; k < commands.size() && results.hasNext(); k++) {
                            completeResponse((CommandData<Object, Object>) commands.get(k), results.next());
                        }
                    }
                }
            } catch (Exception e) {
                in.readerIndex(endIndex);
                if (commandData != null) {
                    commandData.tryFailure(e);
                }
            }

            if (commandData != null && !commandData.isSuccess()) {
                if (error == null) {
                    error = commandData.cause();
                } else if (error != commandData.cause()) {
                    error.addSuppressed(commandData.cause());
                }
            }
        }

        CompletableFuture<Void> promise = commandBatch.getPromise();
        if (error != null) {
            promise.completeExceptionally(error);
        } else {
            promise.complete(null);
        }

        sendNext(channel);
    }

    protected void decode(ByteBuf in, CommandData<Object, Object> data, List<Object> parts,
                          Channel channel, boolean skipConvertor, List<CommandData<?, ?>> commandsData, long partsSize, State state) throws IOException {
        int code = in.readByte();
        if (code == '_') {
            in.skipBytes(2);
            handleResult(data, parts, null, false);
        } else if (code == '+') {
            String result = readString(in, StandardCharsets.UTF_8);

            handleResult(data, parts, result, skipConvertor);
        } else if (code == ',') {
            String str = readString(in, StandardCharsets.US_ASCII);
            Double result;
            if ("nan".equals(str)) {
                result = Double.NaN;
            } else if ("inf".equals(str) || "+inf".equals(str)) {
                result = Double.POSITIVE_INFINITY;
            } else if ("-inf".equals(str)) {
                result = Double.NEGATIVE_INFINITY;
            } else {
                result = Double.valueOf(str);
            }

            handleResult(data, parts, result, skipConvertor);
        } else if (code == '-') {
            String error = readString(in, StandardCharsets.US_ASCII);
            decodeError(error, data, channel, state);
        } else if (code == ':') {
            Long result = readLong(in);
            handleResult(data, parts, result, false);
        } else if (code == '$' || code == '=') {
            ByteBuf buf = readBytes(in);
            Object result = null;
            if (buf != null) {
                if (code == '=') {
                    // a verbatim string starts with its format and a colon, "txt:" for example
                    buf.skipBytes(4);
                }
                Decoder<Object> decoder = selectDecoder(data, parts, partsSize, state);
                result = decoder.decode(buf, state);
            }
            handleResult(data, parts, result, false);
        } else if (code == '*' || code == '>' || code == '~' || code == '%') {
            long size = readLong(in);
            if (code == '%') {
                // a map has a key and a value for each entry
                size *= 2;
            }
            List<Object> respParts = new ArrayList<Object>(Math.max((int) size, 0));

            state.incLevel();

            decodeList(in, data, parts, channel, size, respParts, skipConvertor, commandsData, state);

            state.decLevel();
        } else if (code == '#') {
            long result = 0;
            if ("t".equals(readString(in, StandardCharsets.US_ASCII))) {
                result = 1;
            }
            handleResult(data, parts, result, false);
        } else {
            String dataStr = in.toString(0, in.writerIndex(), StandardCharsets.UTF_8);
            throw new IllegalStateException("Can't decode replay: " + dataStr);
        }
    }

    private void decodeError(String error, CommandData<Object, Object> data, Channel channel, State state) {
        if (error.startsWith("REDIRECT")) {
            String[] errorParts = error.split(" ");
            String addr = errorParts[1];
            if (data != null) {
                data.tryFailure(new RedisRedirectException(new RedisURI(scheme + "://" + addr)));
            }
        } else if (error.startsWith("MOVED")) {
            String[] errorParts = error.split(" ");
            int slot = Integer.parseInt(errorParts[1]);
            String addr = errorParts[2];
            if (data != null) {
                data.tryFailure(new RedisMovedException(slot, new RedisURI(scheme + "://" + addr)));
            }
        } else if (error.startsWith("ASK")) {
            String[] errorParts = error.split(" ");
            int slot = Integer.parseInt(errorParts[1]);
            String addr = errorParts[2];
            if (data != null) {
                data.tryFailure(new RedisAskException(slot, new RedisURI(scheme + "://" + addr)));
            }
        } else if (data == null) {
            onError(channel, error);
        } else if (error.startsWith("TRYAGAIN")) {
            data.tryFailure(new RedisTryAgainException(error
                    + ". channel: " + channel + " data: " + data));
        } else if (error.startsWith("LOADING")) {
            data.tryFailure(new RedisLoadingException(error
                    + ". channel: " + channel + " data: " + data));
        } else if (error.startsWith("OOM")) {
            data.tryFailure(new RedisOutOfMemoryException(error.split("OOM ")[1]
                    + ". channel: " + channel + " data: " + data));
        } else if (error.contains("-OOM ")) {
            data.tryFailure(new RedisOutOfMemoryException(error.split("-OOM ")[1]
                    + ". channel: " + channel + " data: " + data));
        } else if (error.startsWith("NOAUTH")) {
            data.tryFailure(new RedisAuthRequiredException(error
                    + ". channel: " + channel + " data: " + data));
        } else if (error.startsWith("WRONGPASS")) {
            data.tryFailure(new RedisWrongPasswordException(error
                    + ". channel: " + channel + " data: " + data));
        } else if (error.startsWith("CLUSTERDOWN")) {
            data.tryFailure(new RedisClusterDownException(error
                    + ". channel: " + channel + " data: " + data));
        } else if (error.startsWith("MASTERDOWN")) {
            data.tryFailure(new RedisMasterDownException(error
                    + ". channel: " + channel + " data: " + data));
        } else if (error.startsWith("BUSY ")) {
            data.tryFailure(new RedisBusyException(error
                    + ". channel: " + channel + " data: " + data));
        } else if (error.startsWith("WAIT") || error.startsWith("ERR WAIT")) {
            data.tryFailure(new RedisWaitException(error
                    + ". channel: " + channel + " data: " + data));
        } else if (error.startsWith("READONLY")) {
            data.tryFailure(new RedisReadonlyException(error
                    + ". channel: " + channel + " data: " + data));
        } else if (error.startsWith("NOSCRIPT")) {
            data.tryFailure(new RedisNoScriptException(error
                    + ". channel: " + channel + " data: " + data));
        }  else if (error.startsWith("NOREPLICAS")) {
            data.tryFailure(new RedisNoReplicasException(error
                    + ". channel: " + channel + " data: " + data));
        } else {
            RedisException exception = new RedisException(error + ". channel: " + channel + " command: " + LogHelper.toString(data));
            if (error.startsWith("EXECABORT") && state.getReplyOffError() != null) {
                exception.initCause(state.getReplyOffError());
            }
            data.tryFailure(exception);
        }
    }

    protected void onError(Channel channel, String error) {
        log.error("Error message from Redis: {} channel: {}", error, channel);
    }

    private String readString(ByteBuf in, Charset charset) {
        int len = in.bytesBefore((byte) CR);
        String result = in.toString(in.readerIndex(), len, charset);
        in.skipBytes(len + 2);
        return result;
    }

    private int indexOfMulti(List<CommandData<?, ?>> commands) {
        for (int i = 0; i < commands.size(); i++) {
            if (RedisCommands.MULTI.getName().equals(commands.get(i).getCommand().getName())) {
                return i;
            }
        }
        return -1;
    }

    private int indexOfReplyOff(List<CommandData<?, ?>> commands) {
        for (int i = 0; i < commands.size(); i++) {
            CommandData<?, ?> command = commands.get(i);
            if (RedisCommands.CLIENT_REPLY.equals(command.getCommand()) && "OFF".equals(command.getParams()[0])) {
                return i;
            }
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private void decodeList(ByteBuf in, CommandData<Object, Object> data, List<Object> parts,
            Channel channel, long size, List<Object> respParts, boolean skipConvertor, List<CommandData<?, ?>> commandsData, State state)
                    throws IOException {
        if (parts == null && commandsData != null) {
            for (long i = respParts.size(); i < size; i++) {
                CommandData<Object, Object> commandData = (CommandData<Object, Object>) commandsData.get((int) i);
                decode(in, commandData, respParts, channel, skipConvertor, commandsData, size, new State());
                if (commandData.getPromise().isDone() && commandData.getPromise().isCompletedExceptionally()) {
                    data.tryFailure(commandData.cause());
                }
            }
        } else {
            for (long i = respParts.size(); i < size; i++) {
                decode(in, data, respParts, channel, skipConvertor, null, size, state);
            }
        }

        MultiDecoder<Object> decoder = messageDecoder(data, respParts);
        if (decoder == null) {
            return;
        }

        Object result = decoder.decode(respParts, state);
        decodeResult(data, parts, channel, result);
    }

    protected void decodeResult(CommandData<Object, Object> data, List<Object> parts, Channel channel,
            Object result) throws IOException {
        handleResult(data, parts, result, true);
    }

    private void handleResult(CommandData<Object, Object> data, List<Object> parts, Object result, boolean skipConvertor) {
        if (data != null && !skipConvertor) {
            result = data.getCommand().getConvertor().convert(result);
        }
        if (parts != null) {
            parts.add(result);
        } else {
            completeResponse(data, result);
        }
    }

    protected void completeResponse(CommandData<Object, Object> data, Object result) {
        if (data != null) {
            data.getPromise().complete(result);
        }
    }

    protected MultiDecoder<Object> messageDecoder(CommandData<Object, Object> data, List<Object> parts) {
        if (data == null) {
            if (!parts.isEmpty()) {
                log.error("No decoder found for decoding: {}", parts);
            }
            return null;
        }
        return data.getCommand().getReplayMultiDecoder();
    }

    protected Decoder<Object> selectDecoder(CommandData<Object, Object> data, List<Object> parts, long size, State state) {
        if (data == null) {
            return StringCodec.INSTANCE.getValueDecoder();
        }

        MultiDecoder<Object> multiDecoder = data.getCommand().getReplayMultiDecoder();
        int paramIndex = 0;
        if (parts != null) {
            paramIndex = parts.size();
        }
        return multiDecoder.getDecoder(data.getCodec(), paramIndex, state, size, parts);
    }

    private ByteBuf readBytes(ByteBuf in) throws IOException {
        int size = readSize(in);
        if (size == -1) {
            return null;
        }
        ByteBuf buffer = in.readSlice(size);
        int cr = in.readByte();
        int lf = in.readByte();
        if (cr != CR || lf != LF) {
            throw new IOException("Improper line ending: " + cr + ", " + lf);
        }
        return buffer;
    }

    // The length of a bulk reply, or -1 for a null reply.
    private int readSize(ByteBuf in) {
        long size = readLong(in);
        if (size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "Java only supports arrays up to " + Integer.MAX_VALUE + " in size");
        }
        return (int) size;
    }

    // Don't use readString()
    private long readLong(ByteBuf in) {
        int read = in.readByte();
        boolean negative = false;
        if (read == '-') {
            negative = true;
            read = in.readByte();
        } else if (read == '+') {
            read = in.readByte();
        }

        long limit = -Long.MAX_VALUE;
        if (negative) {
            limit = Long.MIN_VALUE;
        }
        long multiplyLimit = limit / 10;

        long value = 0;
        int digits = 0;
        while (read != CR) {
            int digit = read - ZERO;
            if (digit < 0 || digit > 9) {
                throw new NumberFormatException("Invalid character in integer: " + read);
            }
            if (value < multiplyLimit) {
                throw new NumberFormatException("Integer overflow");
            }
            value *= 10;
            if (value < limit + digit) {
                throw new NumberFormatException("Integer overflow");
            }
            value -= digit;
            digits++;
            read = in.readByte();
        }
        if (digits == 0) {
            throw new NumberFormatException("Empty integer");
        }

        in.skipBytes(1);
        if (negative) {
            return value;
        }
        return -value;
    }

}
