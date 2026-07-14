package dev.jonatan.jellycamera;

import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Surface;

import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class CameraEngine {
    private static final class CaptureTag {
        final boolean raw;

        CaptureTag(boolean raw) {
            this.raw = raw;
        }
    }

    interface Listener {
        void onReady(String resolution, boolean rawAvailable, boolean flashAvailable,
                     Range<Integer> evRange, float evStep, boolean frontCamera,
                     boolean focusAvailable);
        void onSessionReady();
        void onSaved(String message);
        void onError(String message);
    }

    private final Context context;
    private final AutoFitTextureView preview;
    private final Listener listener;
    private final CameraManager manager;

    private HandlerThread thread;
    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private CaptureRequest.Builder previewRequest;
    private ImageReader imageReader;
    private CameraCharacteristics characteristics;
    private String cameraId;
    private boolean front;
    private boolean maxDetail;
    private boolean raw;
    private boolean flash;
    private int ev;
    private Size photoSize;
    private Size previewSize;
    private TotalCaptureResult pendingRawResult;
    private Image pendingRawImage;
    private boolean pendingRawFlashRequested;
    private byte[] pendingJpegBytes;
    private TotalCaptureResult pendingJpegResult;
    private Size pendingJpegSize;
    private boolean pendingJpegFlashRequested;
    private volatile int generation;
    private final Runnable openRunnable = this::open;
    private final Runnable restartRunnable = () -> {
        closeCamera();
        if (handler != null) handler.postDelayed(openRunnable, 180);
    };

    CameraEngine(Context context, AutoFitTextureView preview, Listener listener) {
        this.context = context;
        this.preview = preview;
        this.listener = listener;
        this.manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
    }

    void start() {
        if (thread != null) return;
        thread = new HandlerThread("JellyCamera");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(openRunnable);
    }

    void stop() {
        generation++;
        if (thread != null) {
            if (handler != null) {
                handler.removeCallbacks(openRunnable);
                handler.removeCallbacks(restartRunnable);
                handler.post(this::closeCamera);
            }
            thread.quitSafely();
            try { thread.join(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            thread = null;
            handler = null;
        }
    }

    void switchCamera() {
        front = !front;
        restart();
    }

    void setMaxDetail(boolean enabled) {
        if (maxDetail == enabled) return;
        maxDetail = enabled;
        restart();
    }

    void setRaw(boolean enabled) {
        if (raw == enabled) return;
        raw = enabled;
        restart();
    }

    void setFlash(boolean enabled) {
        flash = enabled;
        if (handler != null) handler.post(this::updateRepeating);
    }

    void setEv(int value) {
        ev = value;
        if (handler != null) handler.post(this::updateRepeating);
    }

    private void restart() {
        if (handler == null) return;
        generation++;
        handler.removeCallbacks(openRunnable);
        handler.removeCallbacks(restartRunnable);
        handler.post(restartRunnable);
    }

    @SuppressLint("MissingPermission")
    private void open() {
        if (!preview.isAvailable()) return;
        final int openGeneration = generation;
        try {
            cameraId = findCamera(front);
            characteristics = manager.getCameraCharacteristics(cameraId);
            configureOutputs();
            if (openGeneration != generation) return;
            manager.openCamera(cameraId, cameraCallback(openGeneration), handler);
        } catch (CameraAccessException | IllegalStateException e) {
            listener.onError("Cannot open camera: " + e.getMessage());
        }
    }

    private String findCamera(boolean wantFront) throws CameraAccessException {
        int wanted = wantFront ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        String fallback = manager.getCameraIdList()[0];
        for (String id : manager.getCameraIdList()) {
            Integer facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == wanted) return id;
        }
        return fallback;
    }

    private void configureOutputs() {
        StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) throw new IllegalStateException("Camera reports no output sizes");

        boolean rawSupported = contains(characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW);
        raw = raw && rawSupported;
        int format = raw ? ImageFormat.RAW_SENSOR : ImageFormat.JPEG;
        Size[] available = map.getOutputSizes(format);
        if (available == null || available.length == 0) throw new IllegalStateException("No supported photo output");
        Arrays.sort(available, Comparator.comparingLong(CameraEngine::area).reversed());
        photoSize = raw ? available[0] : (maxDetail ? available[0] : chooseQualitySize(available));

        Size[] previews = map.getOutputSizes(SurfaceTexture.class);
        previewSize = choosePreviewSize(previews);
        preview.post(() -> {
            preview.setAspectRatio(previewSize.getHeight(), previewSize.getWidth());
            configureTransform();
        });

        imageReader = ImageReader.newInstance(photoSize.getWidth(), photoSize.getHeight(), format, 2);
        imageReader.setOnImageAvailableListener(raw ? this::onRawImage : this::onJpegImage, handler);

        Range<Integer> evRange = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        Rational reportedStep = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        Integer lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING);
        Integer maxFocusRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        Float minimumFocusDistance = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        int[] focusModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        boolean focusAvailable = maxFocusRegions != null && maxFocusRegions > 0
                && minimumFocusDistance != null && minimumFocusDistance > 0
                && contains(focusModes, CameraMetadata.CONTROL_AF_MODE_AUTO);
        listener.onReady(label(photoSize), rawSupported, flashAvailable(),
                evRange == null ? new Range<>(0, 0) : evRange,
                reportedStep == null ? 1f : reportedStep.floatValue(),
                lensFacing != null && lensFacing == CameraCharacteristics.LENS_FACING_FRONT,
                focusAvailable);
    }

    private static Size chooseQualitySize(Size[] sizes) {
        final long twelveMp = 12_500_000L;
        for (Size size : sizes) {
            double ratio = size.getWidth() / (double) size.getHeight();
            if (area(size) <= twelveMp && Math.abs(ratio - 4.0 / 3.0) < 0.03) return size;
        }
        for (Size size : sizes) if (area(size) <= twelveMp) return size;
        return sizes[sizes.length - 1];
    }

    private static Size choosePreviewSize(Size[] sizes) {
        return Arrays.stream(sizes)
                .filter(s -> s.getWidth() <= 1920 && s.getHeight() <= 1080)
                .filter(s -> Math.abs(s.getWidth() / (double) s.getHeight() - 4.0 / 3.0) < 0.08)
                .max(Comparator.comparingLong(CameraEngine::area))
                .orElse(sizes[0]);
    }

    private CameraDevice.StateCallback cameraCallback(final int openGeneration) {
        return new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice camera) {
                if (openGeneration != generation || imageReader == null || handler == null) {
                    camera.close();
                    return;
                }
                device = camera;
                createSession(camera, openGeneration);
            }
            @Override public void onDisconnected(CameraDevice camera) {
                camera.close();
                if (device == camera) device = null;
            }
            @Override public void onError(CameraDevice camera, int error) {
                camera.close();
                if (device == camera) device = null;
                if (openGeneration == generation) listener.onError("Camera error " + error);
            }
        };
    }

    private void createSession(CameraDevice camera, final int openGeneration) {
        try {
            final ImageReader reader = imageReader;
            final Size sessionPreviewSize = previewSize;
            SurfaceTexture texture = preview.getSurfaceTexture();
            if (texture == null || reader == null || sessionPreviewSize == null || openGeneration != generation) {
                camera.close();
                return;
            }
            texture.setDefaultBufferSize(sessionPreviewSize.getWidth(), sessionPreviewSize.getHeight());
            Surface previewSurface = new Surface(texture);
            final CaptureRequest.Builder candidateRequest = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            candidateRequest.addTarget(previewSurface);
            applyAutoControls(candidateRequest, false);
            camera.createCaptureSession(Arrays.asList(previewSurface, reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession value) {
                            if (openGeneration != generation || device != camera || imageReader != reader) {
                                value.close();
                                return;
                            }
                            session = value;
                            previewRequest = candidateRequest;
                            if (updateRepeating()) listener.onSessionReady();
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession value) {
                            value.close();
                            if (openGeneration == generation) {
                                listener.onError("This camera rejected the selected output mode");
                            }
                        }
                    }, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            listener.onError("Preview failed: " + e.getMessage());
        }
    }

    private void applyAutoControls(CaptureRequest.Builder request, boolean still) {
        request.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        request.set(CaptureRequest.CONTROL_AF_MODE, front
                ? CameraMetadata.CONTROL_AF_MODE_AUTO : CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        request.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO);
        request.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev);
        request.set(CaptureRequest.CONTROL_AE_MODE, flash && flashAvailable()
                ? CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH : CameraMetadata.CONTROL_AE_MODE_ON);
        if (still) {
            setIfAvailable(request, CaptureRequest.NOISE_REDUCTION_MODE,
                    CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                    CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
            setIfAvailable(request, CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY,
                    CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES);
            setIfAvailable(request, CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY,
                    CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES);
            setIfAvailable(request, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                    CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY,
                    CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES);
        }
    }

    private boolean updateRepeating() {
        if (session == null || previewRequest == null) return false;
        try {
            applyAutoControls(previewRequest, false);
            session.setRepeatingRequest(previewRequest.build(), null, handler);
            return true;
        } catch (CameraAccessException | IllegalArgumentException e) {
            listener.onError("Could not apply camera setting");
            return false;
        }
    }

    boolean capture(int displayRotation) {
        Handler cameraHandler = handler;
        return cameraHandler != null && cameraHandler.post(() -> captureInternal(displayRotation));
    }

    private void captureInternal(int displayRotation) {
        if (device == null || session == null || imageReader == null) {
            listener.onError("Camera is not ready to take a photo");
            return;
        }
        try {
            CaptureRequest.Builder shot = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            shot.addTarget(imageReader.getSurface());
            applyAutoControls(shot, true);
            if (!raw) shot.set(CaptureRequest.JPEG_QUALITY, (byte) 100);
            shot.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(displayRotation));
            shot.setTag(new CaptureTag(raw));
            if (raw) {
                pendingRawFlashRequested = flash && flashAvailable();
            } else {
                pendingJpegBytes = null;
                pendingJpegResult = null;
                pendingJpegSize = photoSize;
                pendingJpegFlashRequested = flash && flashAvailable();
            }
            session.capture(shot.build(), captureCallback, handler);
        } catch (CameraAccessException e) {
            clearPendingCaptureData();
            listener.onError("Capture failed: " + e.getMessage());
        }
    }

    private final CameraCaptureSession.CaptureCallback captureCallback = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult result) {
            boolean rawCapture = r.getTag() instanceof CaptureTag tag ? tag.raw : raw;
            if (rawCapture) {
                pendingRawResult = result;
                saveRawIfReady();
            } else {
                pendingJpegResult = result;
                saveJpegIfReady();
            }
        }
        @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure failure) {
            clearPendingCaptureData();
            listener.onError("The camera did not produce a photo");
        }
    };

    private void onJpegImage(ImageReader reader) {
        Image next = reader.acquireNextImage();
        if (next == null) return;
        try (Image image = next) {
            byte[] bytes = new byte[image.getPlanes()[0].getBuffer().remaining()];
            image.getPlanes()[0].getBuffer().get(bytes);
            pendingJpegBytes = bytes;
            saveJpegIfReady();
        } catch (RuntimeException e) {
            clearPendingCaptureData();
            listener.onError("Could not read photo: " + e.getMessage());
        }
    }

    private void saveJpegIfReady() {
        if (pendingJpegBytes == null || pendingJpegResult == null) return;
        byte[] bytes = pendingJpegBytes;
        TotalCaptureResult result = pendingJpegResult;
        Size capturedSize = pendingJpegSize == null ? photoSize : pendingJpegSize;
        boolean flashRequested = pendingJpegFlashRequested;
        pendingJpegBytes = null;
        pendingJpegResult = null;
        pendingJpegSize = null;
        pendingJpegFlashRequested = false;
        String name = filename("jpg");
        try (PendingMediaOutput output = createOutput(name, "image/jpeg")) {
            output.stream.write(bytes);
            output.publish();
            listener.onSaved(saveResultMessage(result, flashRequested,
                    megapixelLabel(capturedSize) + " JPG"));
        } catch (IOException | RuntimeException e) {
            listener.onError("Could not save photo: " + e.getMessage());
        }
    }

    private void onRawImage(ImageReader reader) {
        if (pendingRawImage != null) pendingRawImage.close();
        pendingRawImage = reader.acquireNextImage();
        saveRawIfReady();
    }

    private void saveRawIfReady() {
        if (pendingRawImage == null || pendingRawResult == null) return;
        Image image = pendingRawImage;
        TotalCaptureResult result = pendingRawResult;
        boolean flashRequested = pendingRawFlashRequested;
        pendingRawImage = null;
        pendingRawResult = null;
        pendingRawFlashRequested = false;
        String name = filename("dng");
        try (Image closeable = image;
             DngCreator creator = new DngCreator(characteristics, result);
             PendingMediaOutput output = createOutput(name, "image/x-adobe-dng")) {
            creator.writeImage(output.stream, closeable);
            output.publish();
            listener.onSaved(saveResultMessage(result, flashRequested, "RAW DNG"));
        } catch (IOException | RuntimeException e) {
            listener.onError("Could not save RAW: " + e.getMessage());
        }
    }

    private PendingMediaOutput createOutput(String name, String mime) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Images.Media.MIME_TYPE, mime);
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/JellyCamera");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        ContentResolver resolver = context.getContentResolver();
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("MediaStore refused the new file");
        OutputStream stream;
        try {
            stream = resolver.openOutputStream(uri);
        } catch (IOException | RuntimeException e) {
            try { resolver.delete(uri, null, null); } catch (RuntimeException ignored) { }
            throw e;
        }
        if (stream == null) {
            try { resolver.delete(uri, null, null); } catch (RuntimeException ignored) { }
            throw new IOException("Could not open the new file");
        }
        return new PendingMediaOutput(resolver, uri, stream);
    }

    private static final class PendingMediaOutput implements AutoCloseable {
        private final ContentResolver resolver;
        private final Uri uri;
        final OutputStream stream;
        private boolean published;

        PendingMediaOutput(ContentResolver resolver, Uri uri, OutputStream stream) {
            this.resolver = resolver;
            this.uri = uri;
            this.stream = stream;
        }

        void publish() throws IOException {
            stream.close();
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(uri, ready, null, null) <= 0) {
                throw new IOException("Could not publish the new file");
            }
            published = true;
        }

        @Override public void close() {
            try { stream.close(); } catch (IOException ignored) { }
            if (!published) {
                try { resolver.delete(uri, null, null); } catch (RuntimeException ignored) { }
            }
        }
    }

    void focus(float viewX, float viewY) {
        int viewWidth = preview.getWidth();
        int viewHeight = preview.getHeight();
        Handler cameraHandler = handler;
        if (cameraHandler == null || viewWidth == 0 || viewHeight == 0) return;
        float normalizedX = Math.max(0f, Math.min(1f, viewX / viewWidth));
        float normalizedY = Math.max(0f, Math.min(1f, viewY / viewHeight));
        int displayRotation = preview.getDisplay() == null
                ? Surface.ROTATION_0 : preview.getDisplay().getRotation();
        cameraHandler.post(() -> focusNormalized(normalizedX, normalizedY, displayRotation));
    }

    private void focusNormalized(float normalizedX, float normalizedY, int displayRotation) {
        if (session == null || previewRequest == null || characteristics == null) return;
        Rect sensor = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Integer maxRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        if (sensor == null || maxRegions == null || maxRegions == 0) return;
        float[] sensorPoint = mapDisplayPointToSensor(normalizedX, normalizedY, displayRotation);
        int x = (int) (sensor.left + sensor.width() * sensorPoint[0]);
        int y = (int) (sensor.top + sensor.height() * sensorPoint[1]);
        int half = Math.max(40, Math.min(sensor.width(), sensor.height()) / 16);
        Rect area = new Rect(clamp(x - half, sensor.left, sensor.right), clamp(y - half, sensor.top, sensor.bottom),
                clamp(x + half, sensor.left, sensor.right), clamp(y + half, sensor.top, sensor.bottom));
        try {
            previewRequest.set(CaptureRequest.CONTROL_AF_REGIONS, new MeteringRectangle[]{
                    new MeteringRectangle(area, MeteringRectangle.METERING_WEIGHT_MAX)});
            previewRequest.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO);
            previewRequest.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            session.capture(previewRequest.build(), null, handler);
            previewRequest.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            session.setRepeatingRequest(previewRequest.build(), null, handler);
        } catch (CameraAccessException | IllegalArgumentException ignored) { }
    }

    Map<String, String> capabilityDetails() {
        Map<String, String> details = new LinkedHashMap<>();
        if (characteristics == null) return details;
        details.put("Camera", front ? "Front" : "Rear");
        details.put("Current output", label(photoSize) + (raw ? " RAW" : " JPG"));
        Integer level = characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        details.put("Camera2 support", levelName(level));
        StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map != null) {
            Size[] jpeg = map.getOutputSizes(ImageFormat.JPEG);
            if (jpeg != null && jpeg.length > 0) {
                Size largest = Arrays.stream(jpeg).max(Comparator.comparingLong(CameraEngine::area)).orElse(jpeg[0]);
                details.put("Largest JPG", label(largest));
            }
        }
        int[] caps = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        details.put("RAW / DNG", availability(contains(caps, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)));
        Range<Integer> iso = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Range<Long> exposure = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Float focus = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        details.put("Manual sensor", availability(contains(caps, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)));
        details.put("ISO range", iso == null ? "Not reported" : iso.toString());
        details.put("Exposure range", exposure == null ? "Not reported" : exposureText(exposure));
        details.put("Manual focus", availability(focus != null && focus > 0));
        Boolean flashInfo = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        details.put("Flash", availability(Boolean.TRUE.equals(flashInfo)));
        return details;
    }

    void configureTransform() {
        if (previewSize == null || preview.getWidth() == 0 || preview.getHeight() == 0) return;
        int rotation = preview.getDisplay() == null ? Surface.ROTATION_0 : preview.getDisplay().getRotation();
        Matrix matrix = new Matrix();
        RectF view = new RectF(0, 0, preview.getWidth(), preview.getHeight());
        RectF buffer = new RectF(0, 0, previewSize.getHeight(), previewSize.getWidth());
        float cx = view.centerX();
        float cy = view.centerY();
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            buffer.offset(cx - buffer.centerX(), cy - buffer.centerY());
            matrix.setRectToRect(view, buffer, Matrix.ScaleToFit.FILL);
            float scale = Math.max(preview.getHeight() / (float) previewSize.getHeight(),
                    preview.getWidth() / (float) previewSize.getWidth());
            matrix.postScale(scale, scale, cx, cy);
            matrix.postRotate(90 * (rotation - 2), cx, cy);
        } else if (rotation == Surface.ROTATION_180) {
            matrix.postRotate(180, cx, cy);
        }
        preview.setTransform(matrix);
    }

    private int jpegOrientation(int displayRotation) {
        int degrees = displayRotationDegrees(displayRotation);
        Integer sensor = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int sensorDegrees = sensor == null ? 0 : sensor;
        return front ? (sensorDegrees + degrees) % 360 : (sensorDegrees - degrees + 360) % 360;
    }

    private float[] mapDisplayPointToSensor(float displayX, float displayY, int displayRotation) {
        Integer sensorValue = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int sensorDegrees = sensorValue == null ? 0 : sensorValue;
        int deviceDegrees = displayRotationDegrees(displayRotation);
        int relativeRotation = front
                ? (sensorDegrees + deviceDegrees) % 360
                : (sensorDegrees - deviceDegrees + 360) % 360;
        return switch (relativeRotation) {
            case 90 -> new float[]{displayY, 1f - displayX};
            case 180 -> new float[]{1f - displayX, 1f - displayY};
            case 270 -> new float[]{1f - displayY, displayX};
            default -> new float[]{displayX, displayY};
        };
    }

    private static int displayRotationDegrees(int displayRotation) {
        return switch (displayRotation) {
            case Surface.ROTATION_90 -> 90;
            case Surface.ROTATION_180 -> 180;
            case Surface.ROTATION_270 -> 270;
            default -> 0;
        };
    }

    private void closeCamera() {
        if (session != null) { session.close(); session = null; }
        if (device != null) { device.close(); device = null; }
        if (imageReader != null) { imageReader.close(); imageReader = null; }
        if (pendingRawImage != null) { pendingRawImage.close(); pendingRawImage = null; }
        clearPendingCaptureData();
    }

    private void clearPendingCaptureData() {
        if (pendingRawImage != null) { pendingRawImage.close(); pendingRawImage = null; }
        pendingRawResult = null;
        pendingRawFlashRequested = false;
        pendingJpegBytes = null;
        pendingJpegResult = null;
        pendingJpegSize = null;
        pendingJpegFlashRequested = false;
    }

    private void setIfAvailable(CaptureRequest.Builder request, CaptureRequest.Key<Integer> key,
                                    int wanted, CameraCharacteristics.Key<int[]> availableKey) {
        int[] modes = characteristics.get(availableKey);
        if (contains(modes, wanted)) request.set(key, wanted);
    }

    private boolean flashAvailable() {
        if (characteristics == null) return false;
        Boolean hardware = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        int[] aeModes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
        return Boolean.TRUE.equals(hardware)
                && contains(aeModes, CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
    }

    private static boolean contains(int[] values, int wanted) {
        if (values == null) return false;
        for (int value : values) if (value == wanted) return true;
        return false;
    }

    private static long area(Size size) { return (long) size.getWidth() * size.getHeight(); }
    private static String label(Size size) {
        return size.getWidth() + "×" + size.getHeight() + " (" + String.format(Locale.US, "%.1f", area(size) / 1_000_000d) + " MP)";
    }
    private static String megapixelLabel(Size size) {
        return String.format(Locale.US, "%.1f MP", area(size) / 1_000_000d);
    }
    private static String filename(String extension) {
        return "JELLY_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date()) + "." + extension;
    }
    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(value, max)); }
    private static String exposureText(Range<Long> range) {
        return "1/" + Math.round(1_000_000_000d / range.getLower()) + "–1/" + Math.round(1_000_000_000d / range.getUpper()) + " s";
    }
    private static String availability(boolean available) { return available ? "Available" : "Unavailable"; }
    private static String saveResultMessage(TotalCaptureResult result, boolean flashRequested, String detail) {
        if (!flashRequested) return "Saved · " + detail;
        Integer state = result.get(CaptureResult.FLASH_STATE);
        boolean fired = state != null && (state == CaptureResult.FLASH_STATE_FIRED
                || state == CaptureResult.FLASH_STATE_PARTIAL);
        return fired ? "Flash fired · photo saved" : "Flash not confirmed · photo saved";
    }
    private static String levelName(Integer level) {
        if (level == null) return "unknown";
        return switch (level) {
            case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY";
            case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED";
            case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL";
            case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3";
            case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL";
            default -> "unknown (" + level + ")";
        };
    }
}
