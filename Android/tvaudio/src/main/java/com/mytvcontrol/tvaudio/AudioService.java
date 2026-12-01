package com.mytvcontrol.tvaudio;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * 擷取電視正在播的聲音（不是麥克風），用 localabstract:mytvaudio 送出。
 * 只接受 ADB（shell / root）連線，電視上的其他 App 讀不到；也沒有開任何網路連接埠。
 * 可以同時傳給多台裝置：聲音只擷取一次，每台各有緩衝和傳送執行緒，慢的那台只丟自己的資料。
 * 格式：4 位元組 "MTA1" + 4 位元組取樣率（big-endian），之後是 16-bit 雙聲道 PCM（little-endian）。
 * 已經滿了就只回 "MTAF" + 4 位元組上限台數，然後關閉。
 */
public class AudioService extends Service {
    static final String EXTRA_RESULT = "result";
    static final String EXTRA_DATA = "data";
    static volatile boolean running;

    private static final String TAG = "mytvaudio";
    private static final String SOCKET = "mytvaudio";
    private static final int RATE = 48000;
    private static final int CHUNK = RATE / 50 * 4; // 20 毫秒
    private static final long IDLE_LIMIT_MS = 10 * 60 * 1000; // 沒人收聽就自己停掉
    private static final int MAX_LISTENERS = 4;   // 每台約 1.5 Mbps
    private static final int QUEUE_CHUNKS = 12;   // 每台最多積 240 毫秒
    private static final long STALL_LIMIT_MS = 10_000; // 這麼久送不出去就斷開，把名額讓出來

    private MediaProjection projection;
    private AudioRecord record;
    private LocalServerSocket server;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private volatile long lastListener;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_NOT_STICKY;
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(
                new NotificationChannel(TAG, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, TAG)
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setContentTitle(getString(R.string.sending))
                .build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        try {
            if (intent == null) throw new IllegalStateException("沒有同意資料");
            start(intent.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED), intent.getParcelableExtra(EXTRA_DATA));
        } catch (Exception e) {
            Log.e(TAG, "無法開始擷取聲音", e);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void start(int result, Intent data) throws IOException {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw new IllegalStateException("沒有錄音權限");
        }
        projection = getSystemService(MediaProjectionManager.class).getMediaProjection(result, data);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                stopSelf();
            }
        }, new Handler(Looper.getMainLooper()));

        AudioPlaybackCaptureConfiguration capture = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        int minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        record = new AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(minimum, CHUNK * 4))
                .setAudioPlaybackCaptureConfig(capture)
                .build();
        record.startRecording();
        server = new LocalServerSocket(SOCKET);
        running = true;
        lastListener = SystemClock.elapsedRealtime();
        new Thread(this::accept, "accept").start();
        new Thread(this::pump, "pump").start();
    }

    private void accept() {
        while (running) {
            try {
                LocalSocket socket = server.accept();
                int uid = socket.getPeerCredentials().getUid();
                if (!running || (uid != 2000 && uid != 0)) { // 只有 ADB 可以聽
                    socket.close();
                    continue;
                }
                if (listeners.size() >= MAX_LISTENERS) { // 只有這條執行緒會新增，不會超收
                    socket.getOutputStream().write(header("MTAF", MAX_LISTENERS));
                    close(socket);
                    continue;
                }
                socket.setSendBufferSize(CHUNK * 8);
                Listener listener = new Listener(socket);
                listeners.add(listener);
                new Thread(listener, "listener").start();
            } catch (IOException e) {
                if (running) Log.w(TAG, "連線失敗", e);
            }
        }
    }

    private static byte[] header(String magic, int value) {
        return ByteBuffer.allocate(8).put(magic.getBytes()).putInt(value).array();
    }

    private void pump() {
        byte[] buffer = new byte[CHUNK];
        AudioRecord source = record;
        while (running) {
            int count = source.read(buffer, 0, buffer.length);
            if (count < 0) break;
            long now = SystemClock.elapsedRealtime();
            if (listeners.isEmpty()) {
                if (now - lastListener > IDLE_LIMIT_MS) break;
                continue; // 沒人聽也要讀掉，下一個聽眾才拿得到最新的聲音
            }
            lastListener = now;
            byte[] chunk = Arrays.copyOf(buffer, count); // 各台共用同一份，之後不再修改
            for (Listener listener : listeners) {
                if (now - listener.lastSent > STALL_LIMIT_MS) listener.drop();
                else listener.offer(chunk);
            }
        }
        source.release();
        if (running) stopSelf();
    }

    /** 一台收聽中的裝置。送資料可能卡住，所以各用一條執行緒。 */
    private final class Listener implements Runnable {
        private final LocalSocket socket;
        private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_CHUNKS);
        private volatile boolean closed;
        volatile long lastSent = SystemClock.elapsedRealtime();

        Listener(LocalSocket socket) {
            this.socket = socket;
        }

        /** 滿了就丟掉最舊的整段，聲音不會越落越後面，左右聲道也不會錯位。 */
        void offer(byte[] chunk) {
            while (!queue.offer(chunk)) queue.poll();
        }

        void drop() {
            closed = true;
            listeners.remove(this);
            close(socket);
        }

        @Override
        public void run() {
            try {
                OutputStream out = socket.getOutputStream();
                out.write(header("MTA1", RATE));
                while (!closed && running) {
                    byte[] chunk = queue.poll(500, TimeUnit.MILLISECONDS);
                    if (chunk == null) continue;
                    out.write(chunk);
                    lastSent = SystemClock.elapsedRealtime();
                }
            } catch (IOException | InterruptedException ignored) {
                // 對方離開
            } finally {
                drop();
            }
        }
    }

    private static void close(LocalSocket socket) {
        if (socket == null) return;
        try {
            socket.shutdownOutput();
            socket.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void onDestroy() {
        boolean wasRunning = running;
        running = false;
        for (Listener listener : listeners) listener.drop();
        if (server != null) {
            // 只 close 不會叫醒 accept()，先自己連一下
            try (LocalSocket wake = new LocalSocket()) {
                wake.connect(new android.net.LocalSocketAddress(SOCKET));
            } catch (IOException ignored) {
            }
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
        if (record != null) {
            if (wasRunning) {
                try {
                    record.stop(); // 讓 pump 的 read 結束，由它自己 release
                } catch (IllegalStateException ignored) {
                }
            } else {
                record.release();
            }
        }
        if (projection != null) projection.stop();
        super.onDestroy();
    }
}
