package com.stamblock.app;

import android.app.Activity;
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

        SharedPreferences prefs = getSharedPreferences("stamblock", Context.MODE_PRIVATE);
        active = prefs.getBoolean("active", false);

        btnPower.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggle();
            }
        });

        updateUi();
    }

    private void toggle() {
        if (active) {
            stopService(new Intent(this, AdBlockVpnService.class));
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
        startService(new Intent(this, AdBlockVpnService.class));
        setActive(true);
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
