package com.taiwanet.kebbi.solo.app;

import com.taiwanet.kebbi.solo.PoseFrame;
import com.taiwanet.kebbi.solo.YuvFrame;

import java.io.Closeable;

/** 一張畫面 → 17 個人體關鍵點（畫面像素座標）。只能由同一條執行緒使用。 */
interface PoseEngine extends Closeable {

    String name();

    /** @param tMs 必須遞增 */
    PoseFrame detect(YuvFrame frame, long tMs);

    @Override
    void close();
}
