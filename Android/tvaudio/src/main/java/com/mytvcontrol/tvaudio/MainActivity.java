package com.mytvcontrol.tvaudio;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.widget.Toast;

/** 向使用者要權限（錄音、擷取聲音），同意後啟動服務並立刻關閉，讓電視回到原本的畫面。 */
public class MainActivity extends Activity {
    private static final int ASK_PERMISSION = 1;
    private static final int ASK_CAPTURE = 2;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) return; // 同意視窗還開著，不要重複詢問
        if (AudioService.running) {
            finish();
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            askCapture();
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, ASK_PERMISSION);
        }
    }

    private void askCapture() {
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        startActivityForResult(manager.createScreenCaptureIntent(), ASK_CAPTURE);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) askCapture();
        else give(R.string.denied);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request != ASK_CAPTURE) return;
        if (result != RESULT_OK || data == null) {
            give(R.string.denied);
            return;
        }
        startForegroundService(new Intent(this, AudioService.class)
                .putExtra(AudioService.EXTRA_RESULT, result)
                .putExtra(AudioService.EXTRA_DATA, data));
        give(R.string.started);
    }

    private void give(int message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        finish();
    }
}
