package com.jcraft.jsch;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;

/** A controlled transport boundary. The production SshPcClient owns all scheduling and result handling. */
public final class ControlledSession extends Session {
    public final AtomicInteger opened = new AtomicInteger();
    public final AtomicInteger disconnected = new AtomicInteger();
    public volatile boolean available = true;
    public final CountDownLatch disconnectObserved = new CountDownLatch(1);
    public volatile Runnable onConnect = () -> {};
    private final Supplier<ChannelExec> channels;
    private final List<ChannelExec> active = new ArrayList<>();

    public ControlledSession(Supplier<ChannelExec> channels) throws JSchException {
        super(new JSch(), "fixture", "fixture.invalid", 22);
        this.channels = channels;
    }

    @Override public boolean isConnected() { return available; }
    @Override public void connect(int timeout) { onConnect.run(); }

    @Override public synchronized Channel openChannel(String type) throws JSchException {
        if (!available) throw new JSchException("fixture connection closed");
        ChannelExec channel = channels.get();
        active.add(channel);
        opened.incrementAndGet();
        return channel;
    }

    @Override public synchronized void disconnect() {
        disconnected.incrementAndGet();
        available = false;
        disconnectObserved.countDown();
        for (ChannelExec channel : active) channel.disconnect();
    }
}

