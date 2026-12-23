package com.taiwanet.kebbi.solo.app;

import com.taiwanet.kebbi.solo.Motors;
import com.taiwanet.kebbi.solo.Timeline;

import java.util.List;

/**
 * 互動模式在另一條執行緒送 ctlMotor，相機與姿態那條不用等 AIDL 來回。
 *
 * <p>每顆馬達只留最新的目標：送的速度跟不上時，舊的目標直接丟掉，不會越積越晚。
 */
final class MotorSender implements AutoCloseable {

    private final KebbiDriver driver;
    private final Timeline.Cmd[] pending = new Timeline.Cmd[Motors.COUNT + 1];
    private final Thread thread;
    /** 一次 ctlMotor 花多久、從交出去到真的送出等多久。 */
    private final Samples callMs, waitMs;
    private final long[] queuedAt = new long[Motors.COUNT + 1];
    private boolean closed;

    MotorSender(KebbiDriver driver, Samples callMs, Samples waitMs) {
        this.driver = driver;
        this.callMs = callMs;
        this.waitMs = waitMs;
        thread = new Thread(this::loop, "ctlMotor");
        thread.start();
    }

    synchronized void send(List<Timeline.Cmd> cmds) {
        long now = System.nanoTime();
        for (Timeline.Cmd c : cmds) {
            if (pending[c.motor] == null) {
                queuedAt[c.motor] = now;
            }
            pending[c.motor] = c;
        }
        notifyAll();
    }

    private void loop() {
        Timeline.Cmd[] batch = new Timeline.Cmd[Motors.COUNT + 1];
        long[] since = new long[Motors.COUNT + 1];
        while (true) {
            synchronized (this) {
                while (!closed && empty()) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (closed) {
                    return;
                }
                for (int m = 1; m <= Motors.COUNT; m++) {
                    batch[m] = pending[m];
                    since[m] = queuedAt[m];
                    pending[m] = null;
                }
            }
            for (int m = 1; m <= Motors.COUNT; m++) {
                if (batch[m] != null) {
                    long t0 = System.nanoTime();
                    waitMs.add((t0 - since[m]) / 1e6);
                    driver.motor(m, batch[m].deg, batch[m].speed);
                    callMs.since(t0);
                }
            }
        }
    }

    private boolean empty() {
        for (int m = 1; m <= Motors.COUNT; m++) {
            if (pending[m] != null) {
                return false;
            }
        }
        return true;
    }

    /** 送完手上的就停（不再送還在排隊的）。 */
    @Override
    public void close() throws InterruptedException {
        synchronized (this) {
            closed = true;
            notifyAll();
        }
        thread.join(1000);
    }
}
