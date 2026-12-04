package com.waydefu.adshield;

import android.app.PendingIntent;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile for one-tap AdShield toggling from the notification shade.
 */
public final class AdShieldTileService extends TileService implements VpnStateStore.Listener {

    @Override
    public void onStartListening() {
        super.onStartListening();
        VpnStateStore.getInstance().addListener(this);
        updateTileState();
    }

    @Override
    public void onStopListening() {
        VpnStateStore.getInstance().removeListener(this);
        super.onStopListening();
    }

    @Override
    public void onStateChanged() {
        updateTileState();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (VpnStateStore.getInstance().isRunning()) {
            AdShieldVpnService.stopService(this);
        } else {
            Intent prepareIntent = VpnService.prepare(this);
            if (prepareIntent == null) {
                AdShieldVpnService.startService(this);
            } else {
                Intent open = new Intent(this, MainActivity.class);
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                open.putExtra(MainActivity.EXTRA_AUTO_START, true);
                if (Build.VERSION.SDK_INT >= 34) {
                    PendingIntent pi = PendingIntent.getActivity(
                            this, 99, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                    startActivityAndCollapse(pi);
                } else {
                    startActivityAndCollapse(open);
                }
            }
        }
        updateTileState();
    }

    private void updateTileState() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean running = VpnStateStore.getInstance().isRunning();
        boolean paused = VpnStateStore.getInstance().isPaused();
        tile.setState(running ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel(getString(R.string.app_name));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (!running) {
                tile.setSubtitle("已關閉");
            } else if (paused) {
                tile.setSubtitle("暫停中");
            } else {
                tile.setSubtitle("攔截中");
            }
        }
        tile.updateTile();
    }
}
