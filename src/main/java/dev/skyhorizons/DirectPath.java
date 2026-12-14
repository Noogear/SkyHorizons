package dev.skyhorizons;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.socket.SocketChannel;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketBundleUnpacker;
import net.minecraft.network.PacketEncoder;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;

final class DirectPath {
    private static final VarHandle PREVIOUS = previous();
    private final ChannelHandlerContext[] chain;

    private static VarHandle previous() {
        try {
            var type = Class.forName("io.netty.channel.AbstractChannelHandlerContext");
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup()).findVarHandle(type, "prev", type);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private DirectPath(ChannelHandlerContext[] chain) {
        this.chain = chain;
    }

    static DirectPath bind(ChannelHandlerContext bridge) {
        if (PREVIOUS == null || !(bridge.channel() instanceof SocketChannel)
            || bridge.executor() != bridge.channel().eventLoop()) return null;
        var pipeline = bridge.pipeline();
        var compressor = pipeline.context("compress");
        if (compressor == null || compressor.handler().getClass() != CompressionEncoder.class
            || compressor.executor() != bridge.executor()) return null;
        var contexts = new ArrayList<ChannelHandlerContext>();
        for (var entry : pipeline) {
            if (contexts.isEmpty()) {
                if (entry.getValue() == compressor.handler()) contexts.add(compressor);
                continue;
            }
            var ctx = pipeline.context(entry.getKey());
            if (ctx == null || ctx.executor() != bridge.executor()) return null;
            var type = ctx.handler().getClass();
            if (contexts.size() == 1) {
                if (type != PacketEncoder.class || !ctx.name().equals("encoder")) return null;
            } else if (ctx == bridge) {
                contexts.add(ctx);
                return new DirectPath(contexts.toArray(ChannelHandlerContext[]::new));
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

    ChannelHandlerContext compressor(int threshold) {
        if (threshold < 0 || ((CompressionEncoder) chain[0].handler()).getThreshold() != threshold) return null;
        return intact(chain) ? chain[0] : null;
    }
}
