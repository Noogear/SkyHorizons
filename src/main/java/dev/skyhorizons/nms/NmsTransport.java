package dev.skyhorizons.nms;

import dev.skyhorizons.core.ChunkKeys;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.papermc.paper.connection.PaperCommonConnection;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.SectionPos;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketBundleUnpacker;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;

/**
 * Private field accessors & zero-allocation Netty direct-pipeline binding in L1 {@code nms}.
 */
public final class NmsTransport {
    private static final VarHandle LISTENER = ReflectionKit.findPrivateField(
        PaperCommonConnection.class, ServerCommonPacketListenerImpl.class, "packetListener");
    private static final VarHandle SECTION_POS = ReflectionKit.findPrivateField(
        ClientboundSectionBlocksUpdatePacket.class, SectionPos.class, "sectionPos");
    private static final VarHandle SECTION_POSITIONS = ReflectionKit.findPrivateField(
        ClientboundSectionBlocksUpdatePacket.class, short[].class, "positions");
    private static final VarHandle SECTION_STATES = ReflectionKit.findPrivateField(
        ClientboundSectionBlocksUpdatePacket.class, BlockState[].class, "states");
    private static final Class<?> ABSTRACT_CTX_CLASS = ReflectionKit.findClass("io.netty.channel.AbstractChannelHandlerContext");
    private static final VarHandle CTX_PREV = ABSTRACT_CTX_CLASS == null ? null : ReflectionKit.findPrivateField(
        ABSTRACT_CTX_CLASS, ABSTRACT_CTX_CLASS, "prev");

    private NmsTransport() {}

    public static SectionPos sectionPos(ClientboundSectionBlocksUpdatePacket packet) {
        return SECTION_POS == null ? null : (SectionPos) SECTION_POS.get(packet);
    }

    public static short[] sectionPositions(ClientboundSectionBlocksUpdatePacket packet) {
        return SECTION_POSITIONS == null ? null : (short[]) SECTION_POSITIONS.get(packet);
    }

    public static BlockState[] sectionStates(ClientboundSectionBlocksUpdatePacket packet) {
        return SECTION_STATES == null ? null : (BlockState[]) SECTION_STATES.get(packet);
    }

    public static Channel channel(Object connection) throws ReflectiveOperationException {
        if (!(connection instanceof PaperCommonConnection<?> paper)) return null;
        if (LISTENER == null) throw new NoSuchFieldException("PaperCommonConnection.packetListener");
        return ((ServerCommonPacketListenerImpl) LISTENER.get(paper)).connection.channel;
    }

    public static ClientboundLevelChunkWithLightPacket moveChunkPacket(
        ClientboundLevelChunkWithLightPacket template, int x, int z
    ) {
        return new ClientboundLevelChunkWithLightPacket(x, z, template.chunkData(), template.lightData());
    }

    public static final class DirectBinding {
        private static final int UNLOAD_BATCH_LIMIT_BYTES = 4096;

        private final ChannelHandlerContext[] chain;
        private final ChannelHandlerContext writeTarget;
        private final CompressionEncoder compressor;
        private final boolean compressed;
        private final boolean preframed;
        private final boolean encrypted;

        private DirectBinding(
            ChannelHandlerContext[] chain, ChannelHandlerContext downstream,
            boolean compressed, boolean preframed, boolean encrypted
        ) {
            this.chain = chain;
            this.writeTarget = downstream != null ? downstream : chain[0];
            this.compressor = compressed ? (CompressionEncoder) chain[preframed ? 1 : 0].handler() : null;
            this.compressed = compressed;
            this.preframed = preframed;
            this.encrypted = encrypted;
        }

        public boolean isPreframed() { return preframed; }
        public boolean isEncrypted() { return encrypted; }

        public ChannelHandlerContext target(int threshold) {
            if (compressor != null) {
                if (threshold < 0 || compressor.getThreshold() != threshold) return null;
            } else if (threshold >= 0) {
                return null;
            }
            return intact(chain) ? writeTarget : null;
        }

        public static boolean intact(ChannelHandlerContext[] chain) {
            if (CTX_PREV == null || chain.length < 2) return false;
            for (int i = chain.length - 1; i > 0; i--) {
                if (chain[i].isRemoved() || CTX_PREV.getVolatile(chain[i]) != chain[i - 1]) return false;
            }
            return !chain[0].isRemoved();
        }

        public String modeLabel() {
            if (preframed) return compressed ? "direct(z+f)" : "direct(raw+f)";
            return compressed ? "direct(z)" : "direct(raw)";
        }

        public static void writeUnloadInto(ByteBuf dst, byte[] forgetPrefix, long pos) {
            dst.writeBytes(forgetPrefix);
            dst.writeLong(pos);
        }

        public static void unloadSingle(ChannelHandlerContext ctx, ChannelHandlerContext directTarget, byte[] forgetPrefix, long pos) {
            if (directTarget != null && forgetPrefix != null) {
                int len = forgetPrefix.length + 8;
                var buf = ctx.alloc().ioBuffer(len, len);
                try {
                    buf.writeBytes(forgetPrefix);
                    buf.writeLong(pos);
                    directTarget.write(buf);
                } catch (Throwable t) {
                    buf.release();
                    throw t;
                }
                return;
            }
            ctx.write(new ClientboundForgetLevelChunkPacket(new ChunkPos(ChunkKeys.x(pos), ChunkKeys.z(pos))));
        }

        public static void unloadBatch(
            ChannelHandlerContext ctx, ChannelHandlerContext directTarget,
            boolean preframed, byte[] forgetPrefix, LongArrayList positions
        ) {
            int count = positions.size();
            if (count == 0) return;
            if (count == 1 || !preframed || directTarget == null || forgetPrefix == null) {
                for (int i = 0; i < count; i++) unloadSingle(ctx, directTarget, forgetPrefix, positions.getLong(i));
                return;
            }
            int frameLen = forgetPrefix.length + 8;
            int maxPerBuf = Math.max(1, UNLOAD_BATCH_LIMIT_BYTES / frameLen);
            int i = 0;
            while (i < count) {
                int batch = Math.min(maxPerBuf, count - i);
                int totalBytes = batch * frameLen;
                var buf = ctx.alloc().ioBuffer(totalBytes, totalBytes);
                try {
                    for (int end = i + batch; i < end; i++) {
                        buf.writeBytes(forgetPrefix);
                        buf.writeLong(positions.getLong(i));
                    }
                    directTarget.write(buf);
                } catch (Throwable t) {
                    buf.release();
                    throw t;
                }
            }
        }

        public static DirectBinding bind(ChannelHandlerContext bridge) {
            if (CTX_PREV == null || !(bridge.channel() instanceof SocketChannel)
                || bridge.executor() != bridge.channel().eventLoop()) return null;
            ChannelPipeline pipeline = bridge.pipeline();
            boolean encrypted = pipeline.context("encrypt") != null;
            ChannelHandlerContext prepender = pipeline.context("prepender");
            boolean canonicalPrepender = prepender != null
                && prepender.handler().getClass() == Varint21LengthFieldPrepender.class
                && prepender.executor() == bridge.executor();
            ChannelHandlerContext compressor = pipeline.context("compress");
            if (compressor != null) {
                if (compressor.handler().getClass() != CompressionEncoder.class
                    || compressor.executor() != bridge.executor()) return null;
                boolean bypassPrep = canonicalPrepender && CTX_PREV.getVolatile(compressor) == prepender;
                return bindFrom(pipeline, bridge, bypassPrep ? prepender : compressor, null, true, bypassPrep, encrypted);
            }
            ChannelHandlerContext encoder = pipeline.context("encoder");
            if (encoder == null || prepender == null
                || encoder.handler().getClass() != PacketEncoder.class
                || encoder.executor() != bridge.executor()
                || prepender.executor() != bridge.executor()
                || CTX_PREV.getVolatile(encoder) != prepender) return null;
            return canonicalPrepender
                ? bindFrom(pipeline, bridge, prepender, null, false, true, encrypted)
                : bindFrom(pipeline, bridge, encoder, prepender, false, false, encrypted);
        }

        private static DirectBinding bindFrom(
            ChannelPipeline pipeline, ChannelHandlerContext bridge,
            ChannelHandlerContext anchor, ChannelHandlerContext downstream,
            boolean compressed, boolean preframed, boolean encrypted
        ) {
            List<ChannelHandlerContext> contexts = new ArrayList<>(6);
            int compIdx = preframed ? 1 : 0;
            int encIdx = compressed ? compIdx + 1 : (preframed ? 1 : 0);
            for (var entry : pipeline) {
                if (contexts.isEmpty()) {
                    if (entry.getValue() == anchor.handler()) contexts.add(anchor);
                    continue;
                }
                ChannelHandlerContext ctx = pipeline.context(entry.getKey());
                if (ctx == null || ctx.executor() != bridge.executor()) return null;
                Class<?> type = ctx.handler().getClass();
                int idx = contexts.size();
                if (compressed && preframed && idx == compIdx) {
                    if (type != CompressionEncoder.class || !"compress".equals(ctx.name())) return null;
                } else if (idx == encIdx && (compressed || preframed)) {
                    if (type != PacketEncoder.class || !"encoder".equals(ctx.name())) return null;
                } else if (ctx == bridge) {
                    contexts.add(ctx);
                    return new DirectBinding(contexts.toArray(ChannelHandlerContext[]::new), downstream, compressed, preframed, encrypted);
                } else if (type != PacketBundleUnpacker.class && !("hackfix".equals(ctx.name())
                    && type.getEnclosingClass() == Connection.class
                    && type.getSuperclass() == ChannelOutboundHandlerAdapter.class)) {
                    return null;
                }
                contexts.add(ctx);
            }
            return null;
        }
    }
}
