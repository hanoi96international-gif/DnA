package de.ayutv.testvpn;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Von der Shell aus: Test-VPN ein- und ausschalten (einen VPN-Dienst darf nur seine eigene App starten). */
public class SwitchActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        startService(new Intent(this, TestVpn.class).setAction(getIntent().getAction()));
        finish();
    }
}
