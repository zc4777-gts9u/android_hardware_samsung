/*
 * SPDX-FileCopyrightText: 2021-2022 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.spenactions;

import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ResultReceiver;
import android.util.Log;

import java.util.function.IntConsumer;

import org.lineageos.spenactions.settings.SettingsUtils;

public class SPenActionsService extends Service {

    private static final String LOG_TAG = "SPenActions/Service";
    private static final String EXTRA_RESET_RESULT = "org.lineageos.spenactions.RESET_RESULT";

    private BluetoothReceiver mBluetoothReceiver;

    public static void resetPen(Context context, IntConsumer onResult) {
        ResultReceiver result = new ResultReceiver(new Handler(Looper.getMainLooper())) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                onResult.accept(resultCode);
            }
        };
        Intent intent = new Intent(context, SPenActionsService.class);
        intent.putExtra(EXTRA_RESET_RESULT, result);
        context.startServiceAsUser(intent, context.getUser());
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ResultReceiver resetResult = intent == null ? null
                : intent.getParcelableExtra(EXTRA_RESET_RESULT, ResultReceiver.class);
        if (!SettingsUtils.isSPenBluetoothEnabled(this)) {
            if (resetResult != null) {
                resetResult.send(R.string.spen_reset_cancelled, null);
            }
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        if (mBluetoothReceiver == null) {
            Log.d(LOG_TAG, "Service started");
            mBluetoothReceiver = new BluetoothReceiver(this);
            registerReceiver(mBluetoothReceiver,
                    new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
            if (resetResult == null) {
                BluetoothAdapter adapter = getSystemService(BluetoothManager.class).getAdapter();
                if (adapter != null) {
                    mBluetoothReceiver.onBluetoothStateChanged(this, adapter.getState());
                }
            }
        }

        if (resetResult != null) {
            mBluetoothReceiver.resetPen(result -> resetResult.send(result, null));
        }

        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (mBluetoothReceiver != null) {
            Log.d(LOG_TAG, "Service stopping");
            unregisterReceiver(mBluetoothReceiver);
            mBluetoothReceiver.close();
        }
        super.onDestroy();
    }
}
