package com.taiwanet.kebbi.solo.app;

import com.taiwanet.kebbi.solo.Frame;
import com.taiwanet.kebbi.solo.PoseFrame;

import java.io.Closeable;

/** 一張畫面 → 17 個人體關鍵點（畫面像素座標）。只能由同一條執行緒使用。 */
interface PoseEngine extends Closeable {

    String name();

    /** @param tMs 必須遞增 */
    PoseFrame detect(Frame frame, long tMs);

    /** 單張照片，和前後的呼叫無關，不沿用上一幀的位置。 */
    PoseFrame detectStill(Frame frame);

    @Override
    void close();
}
