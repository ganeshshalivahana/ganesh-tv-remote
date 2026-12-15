package com.ganesh.tvremote;

import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile: shows connection state; tap toggles the TV
 * power/screen when connected, otherwise opens the remote app.
 */
public final class RemoteTileService extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        AdbClient client = RemoteService.client(this);
        if (client.isConnected()) {
            client.keyevent(26); // POWER
            updateTile();
        } else {
            RemoteService.start(this);
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivityAndCollapse(i);
        }
    }

    private void updateTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean connected = RemoteService.client(this).isConnected();
        tile.setState(connected ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel("TV Power");
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_launcher));
        if (Build.VERSION.SDK_INT >= 29) {
            tile.setSubtitle(connected ? "Connected — tap for power" : "Tap to open remote");
        }
        tile.updateTile();
    }
}
