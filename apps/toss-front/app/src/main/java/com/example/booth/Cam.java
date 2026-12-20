package com.example.booth;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;

import java.util.Collections;

/**
 * 기기 카메라 미리보기. 찍을 때는 화면에 보이는 그대로(회전·좌우반전·가운데 자르기 적용) 가져온다.
 * 토스 프론트 GSI는 센서 방향을 270°로 알려 주지만 실제 버퍼는 이미 바로 서 있다(2026-12-20 기기 확인).
 * 그래서 센서 값을 쓰지 않고, 회전·반전·카메라 번호를 관리자 화면에서 맞춘다.
 */
final class Cam implements TextureView.SurfaceTextureListener {

    static String cameraId = null;  // null = 첫 번째 카메라
    static int rotation = 0;        // 버퍼를 시계 방향으로 돌릴 각도(0/90/180/270)
    static boolean mirror = true;   // 거울처럼 보이게

    interface OnError {
        void failed(String message);
    }

    private final Context ctx;
    private final TextureView view;
    private final OnError onError;
    private HandlerThread thread;
    private Handler bg;
    private CameraDevice device;
    private boolean stopped;
    private Size size;

    Cam(Context ctx, TextureView view, OnError onError) {
        this.ctx = ctx;
        this.view = view;
        this.onError = onError;
        view.setSurfaceTextureListener(this);
    }

    /**
     * 지금 미리보기와 같은 한 장(회전·반전 적용, 가운데 자르기는 합성에서). 사진은 메모리에만 둔다.
     * TextureView.getBitmap()은 setTransform을 반영하지 않으므로 버퍼 비율로 받아 직접 돌린다.
     */
    Bitmap grab() {
        if (size == null) return null;
        Bitmap raw = view.getBitmap(size.getWidth(), size.getHeight());
        if (raw == null) return null;
        Matrix m = new Matrix();
        m.postRotate(rotation);
        if (mirror) m.postScale(-1, 1);
        Bitmap out = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
        if (out != raw) raw.recycle();
        return out;
    }

    void stop() {
        stopped = true;
        if (bg != null) bg.post(() -> {
            if (device != null) device.close();
            device = null;
            thread.quitSafely();
        });
    }

    @SuppressLint("MissingPermission")
    private void start(SurfaceTexture tex) {
        thread = new HandlerThread("cam");
        thread.start();
        bg = new Handler(thread.getLooper());
        CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        try {
            String[] ids = cm.getCameraIdList();
            if (ids.length == 0) throw new IllegalStateException("카메라가 없어요");
            String id = cameraId != null ? cameraId : ids[0];
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            size = pick(map.getOutputSizes(SurfaceTexture.class));
            view.post(() -> transform(rotation));
            tex.setDefaultBufferSize(size.getWidth(), size.getHeight());
            Surface surface = new Surface(tex);
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice cam) {
                    if (stopped) {
                        cam.close();
                        return;
                    }
                    device = cam;
                    try {
                        cam.createCaptureSession(Collections.singletonList(surface),
                                new CameraCaptureSession.StateCallback() {
                                    @Override
                                    public void onConfigured(CameraCaptureSession s) {
                                        try {
                                            CaptureRequest.Builder b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                            b.addTarget(surface);
                                            s.setRepeatingRequest(b.build(), null, bg);
                                        } catch (Exception e) {
                                            fail(e);
                                        }
                                    }

                                    @Override
                                    public void onConfigureFailed(CameraCaptureSession s) {
                                        fail(new IllegalStateException("세션 설정 실패"));
                                    }
                                }, bg);
                    } catch (Exception e) {
                        fail(e);
                    }
                }

                @Override
                public void onDisconnected(CameraDevice cam) {
                    cam.close();
                }

                @Override
                public void onError(CameraDevice cam, int error) {
                    cam.close();
                    fail(new IllegalStateException("카메라 오류 " + error));
                }
            }, bg);
        } catch (Exception e) {
            fail(e);
        }
    }

    private void fail(Exception e) {
        if (!stopped) view.post(() -> onError.failed("카메라를 열지 못했어요 (" + e.getMessage() + ")"));
    }

    /** 4:3 중 가로 1280 이하에서 가장 큰 것. 없으면 첫 번째. */
    private static Size pick(Size[] sizes) {
        Size best = null;
        for (Size s : sizes) {
            if (s.getWidth() * 3 != s.getHeight() * 4 || s.getWidth() > 1280) continue;
            if (best == null || s.getWidth() > best.getWidth()) best = s;
        }
        return best != null ? best : sizes[0];
    }

    /** 버퍼를 view에 꽉 차게(가운데 자르기) 돌리고 반전한다. TextureView 기본은 버퍼를 늘려 채운다. */
    private void transform(int rotation) {
        float vw = view.getWidth(), vh = view.getHeight(), cx = vw / 2, cy = vh / 2;
        float bw = size.getWidth(), bh = size.getHeight();
        boolean odd = rotation % 180 != 0;
        float rw = odd ? bh : bw, rh = odd ? bw : bh;
        Matrix m = new Matrix();
        m.setScale(bw / vw, bh / vh, cx, cy);
        m.postRotate(rotation, cx, cy);
        float s = Math.max(vw / rw, vh / rh);
        m.postScale(s, s, cx, cy);
        if (mirror) m.postScale(-1, 1, cx, cy);
        view.setTransform(m);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture tex, int w, int h) {
        if (!stopped) start(tex);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture tex, int w, int h) {
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture tex) {
        stop();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture tex) {
    }
}
