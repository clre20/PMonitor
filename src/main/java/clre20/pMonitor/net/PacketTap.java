package clre20.pMonitor.net;

import clre20.pMonitor.util.Log;
import clre20.pMonitor.util.Perf;
import clre20.pMonitor.nms.Nms;
import clre20.pMonitor.nms.Ref;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;

import java.util.logging.Logger;

/**
 * 插在玩家連線管線上、位於封包處理器之前的出站處理器：
 * 看到的是尚未編碼的封包物件，交給 {@link ClientState} 更新快取並（若在錄製）記錄。
 * 這裡的任何錯誤都不能影響玩家連線，所以全部攔下來。
 */
public final class PacketTap extends ChannelOutboundHandlerAdapter {

    public static final String NAME = "pmonitor_tap";

    private final ClientState state;
    private final Logger logger;
    private final Class<?> packetClass;
    private boolean warned;
    private ChannelHandlerContext encoder;
    private Object protocol;
    /** 0 = 其他、1 = 設定階段、2 = 遊戲中。 */
    private int phase;
    private int packets;

    public PacketTap(ClientState state, Logger logger) {
        this.state = state;
        this.logger = logger;
        this.packetClass = Nms.get().packets.packet;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (this.packetClass.isInstance(msg)) {
            long t0 = (++this.packets & 63) == 0 ? System.nanoTime() : 0;
            try {
                // 編碼器只有在換階段時才會換，不必每個封包都重新找
                if (this.encoder == null || this.encoder.isRemoved()) {
                    this.encoder = ctx.pipeline().context("encoder");
                    Nms nms = Nms.get();
                    this.protocol = this.encoder == null ? null : nms.protocolOf(this.encoder.handler());
                    String name = this.protocol == null ? "" : nms.protocolName(this.protocol);
                    this.phase = name.equals("PLAY") ? 2 : name.equals("CONFIGURATION") ? 1 : 0;
                }
                if (this.phase != 0) {
                    this.state.onOutbound(msg, this.protocol, this.phase == 2);
                }
            } catch (Throwable t) {
                if (!this.warned) {
                    this.warned = true;
                    Log.warn("packet-error", "type", msg.getClass().getSimpleName(), "error", Ref.rootMessage(t));
                }
            }
            if (t0 != 0) {
                Perf.NETWORK.add((System.nanoTime() - t0) * 64);
            }
        }
        super.write(ctx, msg, promise);
    }

    public ClientState state() {
        return this.state;
    }
}
