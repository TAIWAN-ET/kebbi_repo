package com.taiwanet.kebbi.solo.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;

import com.taiwanet.kebbi.solo.Library;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** 測試開始前先確認環境：模型、相機、女媧服務的版本。 */
final class DeviceInfo {

    private static final String[] PACKAGES = {"com.nuwarobotics.service", "com.nuwarobotics.service.camera"};

    private DeviceInfo() {
    }

    static JSONObject read(Context context, KebbiDriver driver, Library lib)
            throws JSONException, CameraAccessException {
        PackageManager pm = context.getPackageManager();
        JSONObject packages = new JSONObject();
        packages.put(context.getPackageName(), version(pm, context.getPackageName()));
        for (String p : PACKAGES) {
            packages.put(p, version(pm, p));
        }
        JSONArray cameras = new JSONArray();
        CameraManager m = context.getSystemService(CameraManager.class);
        for (String id : m.getCameraIdList()) {
            CameraCharacteristics c = m.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            cameras.put(new JSONObject().put("id", id)
                    .put("facing", facing == null ? "?" : facing == CameraCharacteristics.LENS_FACING_FRONT ? "front"
                            : facing == CameraCharacteristics.LENS_FACING_BACK ? "back" : "external")
                    .put("orientation", c.get(CameraCharacteristics.SENSOR_ORIENTATION)));
        }
        boolean moveNet;
        try (MoveNetEngine e = MoveNetEngine.open(context, 2)) {
            moveNet = e != null;
        }
        return new JSONObject().put("cores", Runtime.getRuntime().availableProcessors()).put("packages", packages)
                .put("cameras", cameras).put("moveNet", moveNet)
                .put("cameraPermission", context.checkSelfPermission(Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED)
                .put("robotReady", driver.ready()).put("faceConnected", driver.faceConnected())
                .put("faceVersion", KebbiDriver.faceVersion(context)).put("faceNames", new JSONObject(lib.faces));
    }

    private static String version(PackageManager pm, String name) {
        try {
            PackageInfo p = pm.getPackageInfo(name, 0);
            return p.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "沒有安裝";
        }
    }
}
