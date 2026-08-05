package com.stamblock.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.net.VpnService;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

public class MainActivity extends Activity {

    private static final int REQ_VPN = 1001;

    private Button btnPower;
    private TextView txtStatus;
    private boolean active = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        btnPower = (Button) findViewById(R.id.btn_power);
        txtStatus = (TextView) findViewById(R.id.txt_status);

        btnPower.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggle();
            }
        });

        syncState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Synka knappen med verkligheten: VPN:en kan ha dött eller stängts
        // av i systemet utan att appen vet om det.
        syncState();
    }

    private void syncState() {
        boolean actuallyRunning = AdBlockVpnService.isRunning || isVpnServiceRunning();
        setActive(actuallyRunning);
    }

    private boolean isVpnServiceRunning() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            for (ActivityManager.RunningServiceInfo s : am.getRunningServices(Integer.MAX_VALUE)) {
                if (AdBlockVpnService.class.getName().equals(s.service.getClassName())) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void toggle() {
        if (active) {
            // Tydliga av-kommandon: be tjänsten stoppa sig själv (ACTION_STOP)
            // och stoppa den direkt som reserv. Inga zombie-omstarter längre.
            Intent stop = new Intent(this, AdBlockVpnService.class)
                    .setAction(AdBlockVpnService.ACTION_STOP);
            try {
                startService(stop);
            } catch (Exception ignored) {
            }
            stopService(stop);
            setActive(false);
        } else {
            Intent intent = VpnService.prepare(this);
            if (intent != null) {
                // Android frågar om VPN-tillstånd första gången
                startActivityForResult(intent, REQ_VPN);
            } else {
                startVpn();
            }
        }
    }

    private void startVpn() {
        Intent start = new Intent(this, AdBlockVpnService.class)
                .setAction(AdBlockVpnService.ACTION_START);
        try {
            startService(start);
            setActive(true);
        } catch (Exception e) {
            setActive(false);
        }
    }

    private void setActive(boolean a) {
        active = a;
        getSharedPreferences("stamblock", Context.MODE_PRIVATE)
                .edit().putBoolean("active", a).apply();
        updateUi();
    }

    private void updateUi() {
        GradientDrawable bg = (GradientDrawable) btnPower.getBackground();
        if (active) {
            bg.setColor(0xFF4CAF50); // grön = på
            btnPower.setText(R.string.power_on);
            txtStatus.setText(R.string.status_on);
        } else {
            bg.setColor(0xFFF44336); // röd = av
            btnPower.setText(R.string.power_off);
            txtStatus.setText(R.string.status_off);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                startVpn();
            }
        }
    }
}
