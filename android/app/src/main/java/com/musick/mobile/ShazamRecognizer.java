package com.musick.mobile;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Native music recognition (Shazam) matching Auralys's pipeline:
 * 16 kHz mono PCM recording -> Hanning window (2048) FFT -> Shazam fingerprint -> amp.shazam.com.
 */
public final class ShazamRecognizer {
    private static final int SAMPLE_RATE = 16000;
    private static final int WINDOW_SIZE = 2048;
    private static final int STEP_SIZE = 1024;
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final double[] HANNING = new double[WINDOW_SIZE];
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build();

    static {
        for (int i = 0; i < WINDOW_SIZE; i++) {
            HANNING[i] = 0.5d * (1.0d - Math.cos((2.0d * Math.PI * (i + 1)) / (WINDOW_SIZE + 1)));
        }
    }

    private ShazamRecognizer() {}

    public static JSONObject recognizeFromMic(Context ctx, int durationSec) throws Exception {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("Microphone permission not granted");
        }
        int recordSec = Math.max(3, Math.min(10, durationSec));
        int targetSamples = SAMPLE_RATE * recordSec;
        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        int bufferSize = Math.max(minBuf * 2, SAMPLE_RATE * 2);

        AudioRecord recorder = new AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
        );
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            recorder.release();
            throw new IllegalStateException("AudioRecord initialization failed");
        }

        short[] samples = new short[targetSamples];
        int offset = 0;
        try {
            recorder.startRecording();
            while (offset < targetSamples) {
                int read = recorder.read(samples, offset, Math.min(2048, targetSamples - offset));
                if (read <= 0) break;
                offset += read;
            }
        } finally {
            try {
                recorder.stop();
            } catch (Throwable ignored) {}
            recorder.release();
        }

        if (offset < WINDOW_SIZE) {
            throw new IllegalStateException("Insufficient audio recorded");
        }

        String signatureUri = generateSignatureUri(samples, offset);
        long timestampMs = System.currentTimeMillis();
        String uuidA = UUID.randomUUID().toString().toUpperCase();
        String uuidB = UUID.randomUUID().toString().toUpperCase();
        String url = "https://amp.shazam.com/discovery/v5/en/US/android/-/tag/" + uuidA + "/" + uuidB
                + "?sync=true&webv3=true&sampling=true&connected=&shazamapiversion=v3&sharehub=true&video=v3";

        JSONObject sigObj = new JSONObject()
                .put("uri", signatureUri)
                .put("samplems", (long) ((offset * 1000.0) / SAMPLE_RATE));
        JSONObject payload = new JSONObject()
                .put("signature", sigObj)
                .put("timestamp", timestampMs)
                .put("timezone", "Asia/Jakarta")
                .put("geolocation", new JSONObject().put("altitude", 0).put("latitude", 0).put("longitude", 0));

        Request req = new Request.Builder()
                .url(url)
                .addHeader("Content-Type", "application/json")
                .addHeader("User-Agent", "Dalvik/2.1.0 (Linux; U; Android " + Build.VERSION.RELEASE + ")")
                .post(RequestBody.create(payload.toString(), JSON_TYPE))
                .build();

        try (Response res = CLIENT.newCall(req).execute()) {
            ResponseBody body = res.body();
            String bodyStr = body != null ? body.string() : "{}";
            if (!res.isSuccessful()) {
                throw new Exception("Shazam HTTP " + res.code() + ": " + bodyStr);
            }
            JSONObject json = new JSONObject(bodyStr);
            JSONObject track = json.optJSONObject("track");
            JSONObject out = new JSONObject();
            if (track == null) {
                out.put("matched", false);
                return out;
            }
            out.put("matched", true);
            out.put("title", track.optString("title", ""));
            out.put("artist", track.optString("subtitle", ""));
            JSONObject images = track.optJSONObject("images");
            out.put("coverUrl", images != null ? images.optString("coverart", "") : "");
            return out;
        }
    }

    private static String generateSignatureUri(short[] samples, int length) throws Exception {
        // Build Shazam signature v1 container (magic 0xCAFE2580, CRC32, sample count, band peaks)
        ByteArrayOutputStream bandsOut = new ByteArrayOutputStream();
        double[] real = new double[WINDOW_SIZE];
        double[] imag = new double[WINDOW_SIZE];

        int[] bandMins = {250, 520, 1450, 3500};
        int[] bandMaxs = {520, 1450, 3500, 5500};
        @SuppressWarnings("unchecked")
        List<byte[]>[] bandEntries = new List[]{new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>()};

        int stripe = 0;
        for (int pos = 0; pos + WINDOW_SIZE <= length; pos += STEP_SIZE, stripe++) {
            for (int i = 0; i < WINDOW_SIZE; i++) {
                real[i] = samples[pos + i] * HANNING[i];
                imag[i] = 0.0;
            }
            fft(real, imag);

            for (int b = 0; b < 4; b++) {
                int binMin = (int) ((bandMins[b] * WINDOW_SIZE) / (double) SAMPLE_RATE);
                int binMax = Math.min(WINDOW_SIZE / 2 - 1, (int) ((bandMaxs[b] * WINDOW_SIZE) / (double) SAMPLE_RATE));
                double bestMag = 0.0;
                int bestBin = -1;
                for (int k = Math.max(1, binMin); k <= binMax; k++) {
                    double mag = real[k] * real[k] + imag[k] * imag[k];
                    if (mag > bestMag) {
                        bestMag = mag;
                        bestBin = k;
                    }
                }
                if (bestBin > 0 && bestMag > 1e7) {
                    int logMag = Math.min(65535, Math.max(1, (int) (Math.log(bestMag) * 1000.0)));
                    int freqPass = (int) ((bestBin * (double) SAMPLE_RATE) / WINDOW_SIZE * 64.0 / 16.0);
                    ByteBuffer bb = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN);
                    bb.put((byte) 1);
                    bb.putShort((short) logMag);
                    bb.putShort((short) freqPass);
                    bb.put((byte) (stripe & 0xff));
                    bandEntries[b].add(bb.array());
                }
            }
        }

        for (int b = 0; b < 4; b++) {
            if (!bandEntries[b].isEmpty()) {
                ByteArrayOutputStream chunk = new ByteArrayOutputStream();
                for (byte[] entry : bandEntries[b]) chunk.write(entry);
                byte[] chunkBytes = chunk.toByteArray();
                writeLE32(bandsOut, 0x60030040 + b);
                writeLE32(bandsOut, chunkBytes.length);
                bandsOut.write(chunkBytes);
                while (bandsOut.size() % 4 != 0) bandsOut.write(0);
            }
        }

        byte[] payload = bandsOut.toByteArray();
        ByteArrayOutputStream headerAndPayload = new ByteArrayOutputStream();
        writeLE32(headerAndPayload, 0); // size placeholder
        writeLE32(headerAndPayload, 0x94119C00);
        writeLE32(headerAndPayload, 0);
        writeLE32(headerAndPayload, 0);
        writeLE32(headerAndPayload, 0x20000000 | ((3 << 27))); // 16kHz
        writeLE32(headerAndPayload, 0);
        writeLE32(headerAndPayload, 0);
        writeLE32(headerAndPayload, (int) ((length / (double) SAMPLE_RATE) * 16000.0));
        writeLE32(headerAndPayload, 0x40000000);
        writeLE32(headerAndPayload, payload.length + 8);
        writeLE32(headerAndPayload, 0xCAFE2580);
        headerAndPayload.write(payload);

        byte[] raw = headerAndPayload.toByteArray();
        // Wrap with 8-byte magic + CRC32 + length
        ByteArrayOutputStream finalOut = new ByteArrayOutputStream();
        writeLE32(finalOut, 0xCAFE2580);
        CRC32 crc = new CRC32();
        crc.update(raw, 8, raw.length - 8);
        writeLE32(finalOut, (int) crc.getValue());
        finalOut.write(raw, 8, raw.length - 8);
        return "data:audio/vnd.shazam.sig;base64," + Base64.getEncoder().encodeToString(finalOut.toByteArray());
    }

    private static void writeLE32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
        out.write((v >> 16) & 0xff);
        out.write((v >> 24) & 0xff);
    }

    private static void fft(double[] real, double[] imag) {
        int n = real.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double tr = real[i]; real[i] = real[j]; real[j] = tr;
                double ti = imag[i]; imag[i] = imag[j]; imag[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0 * Math.PI / len;
            double wlenR = Math.cos(ang);
            double wlenI = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double wR = 1.0, wI = 0.0;
                for (int j = 0; j < len / 2; j++) {
                    double uR = real[i + j], uI = imag[i + j];
                    double vR = real[i + j + len / 2] * wR - imag[i + j + len / 2] * wI;
                    double vI = real[i + j + len / 2] * wI + imag[i + j + len / 2] * wR;
                    real[i + j] = uR + vR;
                    imag[i + j] = uI + vI;
                    real[i + j + len / 2] = uR - vR;
                    imag[i + j + len / 2] = uI - vI;
                    double nextWR = wR * wlenR - wI * wlenI;
                    wI = wR * wlenI + wI * wlenR;
                    wR = nextWR;
                }
            }
        }
    }
}
