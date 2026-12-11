/*
 * SPDX-FileCopyrightText: 2021-2022 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.spenactions;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

import java.util.function.IntConsumer;

import org.lineageos.spenactions.settings.SettingsUtils;

import vendor.samsung.hardware.spen.ISPen;

public class SPenConnectionManager extends BroadcastReceiver {

    private static final String LOG_TAG = "SPenActions/SPenConnectionManager";
    private static final long RECONNECT_DELAY_MS = 2_000;

    private final Context mContext;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mReconnect = () -> {
        try {
            connect(false);
        } catch (RemoteException e) {
            Log.e(LOG_TAG, "Failed to reconnect S Pen", e);
        }
    };
    private ISPen mSPenHAL;
    private BluetoothDevice mSpen;
    private BluetoothGatt mGatt;
    private DockedSPenReset mDockedReset;
    private String mCurrentBleSpenAddr;

    public SPenConnectionManager(Context context) {
        mContext = context;
        mSPenHAL = ISPen.Stub.asInterface(ServiceManager.waitForDeclaredService(
                ISPen.DESCRIPTOR + "/default"));

        context.registerReceiver(this, new IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST));
    }

    private void reportBatteryState(int level, boolean charging) {
        SettingsUtils.setIntPreference(mContext, SettingsUtils.SPEN_BATTERY_VALUE, level);
        SettingsUtils.setBooleanPreference(mContext, SettingsUtils.SPEN_BATTERY_CHARGING, charging);

        Intent intent = new Intent(SettingsUtils.ACTION_SPEN_BATTERY_CHANGED);
        intent.setPackage(mContext.getPackageName());
        intent.putExtra(SettingsUtils.EXTRA_BATTERY_LEVEL, level);
        intent.putExtra(SettingsUtils.EXTRA_BATTERY_CHARGING, charging);
        mContext.sendBroadcast(intent);
    }

    public void connect() throws RemoteException {
        connect(true);
    }

    private void connect(boolean discoverIfMissing) throws RemoteException {
        BluetoothAdapter btAdapter = mContext.getSystemService(BluetoothManager.class)
                .getAdapter();
        if (!SettingsUtils.isSPenBluetoothEnabled(mContext) || btAdapter == null
                || !btAdapter.isEnabled() || mGatt != null || mDockedReset != null
                || BluetoothUtils.isResetInProgress()) {
            return;
        }

        mCurrentBleSpenAddr = mSPenHAL.getMACAddress();
        if (!BluetoothAdapter.checkBluetoothAddress(mCurrentBleSpenAddr)
                || "00:00:00:00:00:00".equals(mCurrentBleSpenAddr)) {
            if (discoverIfMissing) {
                startReset(false, progress -> {}, result -> {
                    if (result == R.string.spen_reset_connecting) {
                        mHandler.post(mReconnect);
                    }
                });
            }
            return;
        }

        mSpen = btAdapter.getRemoteDevice(mCurrentBleSpenAddr);

        if (!mSPenHAL.isCharging()) {
            mSPenHAL.setCharging(true);
        }

        // Serialize GATT callbacks with service start, disconnect and shutdown.
        mGatt = mSpen.connectGatt(mContext, false, new SPenGattCallback(this, mContext),
                BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, mHandler);
    }

    public void onConnected() {
        try {
            mSPenHAL.setMACAddress(mCurrentBleSpenAddr);
        } catch (RemoteException ex) {
            ex.printStackTrace();
        }
    }

    boolean isCurrentGatt(BluetoothGatt gatt) {
        return mGatt == gatt && SettingsUtils.isSPenBluetoothEnabled(mContext);
    }

    void onDisconnected(BluetoothGatt gatt) {
        mGatt = null;
        gatt.close();
        reportBatteryState(-1, false);
        mHandler.postDelayed(mReconnect, RECONNECT_DELAY_MS);
    }

    void resetPen(IntConsumer onResult) {
        mHandler.removeCallbacks(mReconnect);
        cancelReset();
        // The docked pen must be disconnected before it can advertise again.
        closeGatt();
        mSpen = null;
        reportBatteryState(-1, false);
        startReset(true, onResult, result -> {
            if (result != R.string.spen_reset_cancelled
                    && result != R.string.spen_reset_bluetooth_off) {
                mHandler.post(mReconnect);
            }
            onResult.accept(result);
        });
    }

    private void startReset(boolean forgetBond, IntConsumer onProgress, IntConsumer onResult) {
        if (!mContext.getResources().getBoolean(R.bool.config_useDockedSPenReset)) {
            BluetoothUtils.resetSPenMAC(mContext, forgetBond, onResult);
            return;
        }

        BluetoothAdapter adapter = mContext.getSystemService(BluetoothManager.class).getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            onResult.accept(R.string.spen_reset_bluetooth_off);
            return;
        }

        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        try {
            if (scanner == null || mSPenHAL.getInterfaceVersion() < 3) {
                Log.e(LOG_TAG, "S Pen dock reset requires a Bluetooth scanner and S Pen HAL V3");
                onResult.accept(R.string.spen_reset_failed);
                return;
            }
        } catch (RemoteException e) {
            Log.e(LOG_TAG, "Could not query the S Pen HAL", e);
            onResult.accept(R.string.spen_reset_failed);
            return;
        }

        PowerManager powerManager = mContext.getSystemService(PowerManager.class);
        mDockedReset = new DockedSPenReset(adapter, scanner, mSPenHAL, powerManager, forgetBond,
                onProgress, result -> {
                    mDockedReset = null;
                    onResult.accept(result);
                });
        mDockedReset.start();
    }

    private void cancelReset() {
        if (mDockedReset != null) {
            mDockedReset.cancel();
        }
        BluetoothUtils.cancelSPenReset();
    }

    private void closeGatt() {
        BluetoothGatt gatt = mGatt;
        mGatt = null;
        if (gatt != null) {
            gatt.disconnect();
            gatt.close();
        }
    }

    public void disconnect() throws RemoteException {
        mHandler.removeCallbacks(mReconnect);
        cancelReset();
        closeGatt();
        if (mSpen != null) {
            mSpen.disconnect();
            mSpen = null;
        }

        mSPenHAL.setCharging(false);
        reportBatteryState(-1, false);
    }

    void close() throws RemoteException {
        mContext.unregisterReceiver(this);
        disconnect();
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);

        if (mSpen != null && mSpen.getAddress().equals(device.getAddress())) {
            device.setPairingConfirmation(true);
            abortBroadcast(); // Prevent Settings from receiving the broadcast message
        }
    }

}
