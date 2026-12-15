package dev.skyhorizons.stream;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketBundleUnpacker;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.Varint21LengthFieldPrepender;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;

public final class DirectPath {
    private static final VarHandle PREVIOUS = previous();
    private final ChannelHandlerContext[] chain;
    private final ChannelHandlerContext downstream;
    private final boolean compressed;
    private final boolean preframed;

    private static VarHandle previous() {
        try {
            var type = Class.forName("io.netty.channel.AbstractChannelHandlerContext");
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup()).findVarHandle(type, "prev", type);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private DirectPath(ChannelHandlerContext[] chain, ChannelHandlerContext downstream,
                       boolean compressed, boolean preframed) {
        this.chain = chain;
        this.downstream = downstream;
        this.compressed = compressed;
        this.preframed = preframed;
    }

    static DirectPath bind(ChannelHandlerContext bridge) {
        if (PREVIOUS == null || !(bridge.channel() instanceof SocketChannel)
            || bridge.executor() != bridge.channel().eventLoop()) return null;
        var pipeline = bridge.pipeline();
        var prepender = pipeline.context("prepender");
        boolean canonicalPrepender = prepender != null
            && prepender.handler().getClass() == Varint21LengthFieldPrepender.class
            && prepender.executor() == bridge.executor();
        var compressor = pipeline.context("compress");
        if (compressor != null) {
            if (compressor.handler().getClass() != CompressionEncoder.class
                || compressor.executor() != bridge.executor()) return null;
            boolean bypassPrep = canonicalPrepender && PREVIOUS.getVolatile(compressor) == prepender;
            return bindFrom(pipeline, bridge, bypassPrep ? prepender : compressor, null, true, bypassPrep);
        }
        // Uncompressed backend (e.g. Velocity with network-compression-threshold=-1): bypass PacketEncoder directly.
        var encoder = pipeline.context("encoder");
        if (encoder == null || prepender == null
            || encoder.handler().getClass() != PacketEncoder.class
            || encoder.executor() != bridge.executor()
            || prepender.executor() != bridge.executor()
            || PREVIOUS.getVolatile(encoder) != prepender) return null;
        if (canonicalPrepender) {
            return bindFrom(pipeline, bridge, prepender, null, false, true);
        }
        return bindFrom(pipeline, bridge, encoder, prepender, false, false);
    }

    private static DirectPath bindFrom(ChannelPipeline pipeline, ChannelHandlerContext bridge,
                                       ChannelHandlerContext anchor, ChannelHandlerContext downstream,
                                       boolean compressed, boolean preframed) {
        var contexts = new ArrayList<ChannelHandlerContext>();
        int compIdx = preframed ? 1 : 0;
        int encIdx = compressed ? compIdx + 1 : (preframed ? 1 : 0);
        for (var entry : pipeline) {
            if (contexts.isEmpty()) {
                if (entry.getValue() == anchor.handler()) contexts.add(anchor);
                continue;
            }
            var ctx = pipeline.context(entry.getKey());
            if (ctx == null || ctx.executor() != bridge.executor()) return null;
            var type = ctx.handler().getClass();
            int idx = contexts.size();
            if (compressed && preframed && idx == compIdx) {
                if (type != CompressionEncoder.class || !ctx.name().equals("compress")) return null;
            } else if (idx == encIdx && (compressed || preframed)) {
                if (type != PacketEncoder.class || !ctx.name().equals("encoder")) return null;
            } else if (ctx == bridge) {
                contexts.add(ctx);
                return new DirectPath(contexts.toArray(ChannelHandlerContext[]::new), downstream, compressed, preframed);
            } else if (type != PacketBundleUnpacker.class && !(ctx.name().equals("hackfix")
                && type.getEnclosingClass() == Connection.class && type.getSuperclass() == ChannelOutboundHandlerAdapter.class)) {
                return null;
            }
            contexts.add(ctx);
        }
        return null;
    }

    // A protocol plugin can insert a handler without removing either previously validated endpoint.
    static boolean intact(ChannelHandlerContext[] chain) {
        if (PREVIOUS == null) return false;
        for (int i = chain.length - 1; i > 0; i--) {
            if (chain[i].isRemoved() || PREVIOUS.getVolatile(chain[i]) != chain[i - 1]) return false;
        }
        return !chain[0].isRemoved();
    }

    boolean isCompressed() {
        return compressed;
    }

    boolean isPreframed() {
        return preframed;
    }

    ChannelHandlerContext target(int threshold) {
        if (compressed) {
            int compIdx = preframed ? 1 : 0;
            if (threshold < 0 || ((CompressionEncoder) chain[compIdx].handler()).getThreshold() != threshold) return null;
        } else {
            if (threshold >= 0) return null;
            if (!preframed && (downstream == null || downstream.isRemoved()
                || PREVIOUS.getVolatile(chain[0]) != downstream)) return null;
        }
        return intact(chain) ? chain[0] : null;
    }
}
