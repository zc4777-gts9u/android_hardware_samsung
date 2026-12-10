/*
 * SPDX-FileCopyrightText: 2022 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.spenactions;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Log;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.IntConsumer;

import org.lineageos.spenactions.settings.SettingsUtils;

import vendor.samsung.hardware.spen.ISPen;

public class BluetoothUtils {

    private static final String LOG_TAG = "SPenActions/BluetoothUtils";

    private static final long RESET_TIMEOUT_MS = 60_000;
    private static final long SCAN_START_DELAY_MS = 350;
    private static final long UNBOND_TIMEOUT_MS = 5_000;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Executor RESET_EXECUTOR = Executors.newSingleThreadExecutor();

    private static ResetScan sResetScan;

    public static void resetSPenMAC(Context context) {
        resetSPenMAC(context, false, result -> {});
    }

    public static void resetSPenMAC(Context context, IntConsumer onResult) {
        resetSPenMAC(context, true, onResult);
    }

    private static void resetSPenMAC(Context context, boolean forgetBond, IntConsumer onResult) {
        BluetoothAdapter adapter = context.getSystemService(BluetoothManager.class).getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            onResult.accept(R.string.spen_reset_bluetooth_off);
            return;
        }
        if (!SettingsUtils.isSPenBluetoothEnabled(context)) {
            onResult.accept(R.string.spen_reset_cancelled);
            return;
        }

        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        ISPen hal = ISPen.Stub.asInterface(ServiceManager.checkService(
                ISPen.DESCRIPTOR + "/default"));
        if (scanner == null || hal == null) {
            onResult.accept(R.string.spen_reset_failed);
            return;
        }

        cancelSPenReset();
        ResetScan scan = new ResetScan(context.getApplicationContext(), scanner, hal,
                forgetBond, onResult);
        sResetScan = scan;
        scan.start();
    }

    static void cancelSPenReset() {
        if (sResetScan != null) {
            sResetScan.finish(R.string.spen_reset_cancelled);
        }
    }

    private static final class ResetScan extends ScanCallback {
        private final Context mContext;
        private final BluetoothLeScanner mScanner;
        private final ISPen mHal;
        private final boolean mForgetBond;
        private final IntConsumer mOnResult;
        private final Runnable mTimeout = () -> {
            Log.i(LOG_TAG, "S Pen scan timed out");
            finish(R.string.spen_reset_not_found);
        };
        private final Runnable mCheckBond = this::checkBond;
        private long mUnbondDeadline;

        private volatile boolean mFinished;
        private boolean mChargerReady;
        private BluetoothDevice mScannedPen;

        ResetScan(Context context, BluetoothLeScanner scanner, ISPen hal,
                boolean forgetBond, IntConsumer onResult) {
            mContext = context;
            mScanner = scanner;
            mHal = hal;
            mForgetBond = forgetBond;
            mOnResult = onResult;
        }

        void start() {
            ScanFilter filter = new ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid.fromString(
                            mContext.getString(R.string.config_sPenServiceUuid)))
                    .build();
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            try {
                mScanner.startScan(List.of(filter), settings, this);
            } catch (IllegalStateException | SecurityException e) {
                Log.e(LOG_TAG, "Failed to start S Pen scan", e);
                finish(R.string.spen_reset_failed);
                return;
            }

            MAIN_HANDLER.postDelayed(mTimeout, RESET_TIMEOUT_MS);
            // Start scanning first so we can receive the short advertising burst from the pen.
            MAIN_HANDLER.postDelayed(() -> RESET_EXECUTOR.execute(this::restartCharging),
                    SCAN_START_DELAY_MS);
        }

        private void restartCharging() {
            if (mFinished) {
                return;
            }
            try {
                mHal.setCharging(false);
                if (mFinished) {
                    return;
                }
                boolean charging = mHal.setCharging(true);
                MAIN_HANDLER.post(() -> {
                    if (mFinished) {
                        return;
                    }
                    if (!charging) {
                        Log.w(LOG_TAG, "S Pen charging did not restart");
                        finish(R.string.spen_reset_failed);
                        return;
                    }
                    mChargerReady = true;
                    connectIfReady();
                });
            } catch (RemoteException e) {
                Log.e(LOG_TAG, "Failed to restart S Pen charging", e);
                MAIN_HANDLER.post(() -> finish(R.string.spen_reset_failed));
            }
        }

        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (mFinished || mScannedPen != null || !result.isConnectable()) {
                return;
            }
            mScannedPen = result.getDevice();
            connectIfReady();
        }

        @Override
        public void onScanFailed(int errorCode) {
            Log.e(LOG_TAG, "S Pen scan failed with code " + errorCode);
            finish(R.string.spen_reset_failed);
        }

        private void connectIfReady() {
            if (!mChargerReady || mScannedPen == null) {
                return;
            }
            if (!SettingsUtils.isSPenBluetoothEnabled(mContext)) {
                finish(R.string.spen_reset_cancelled);
                return;
            }

            MAIN_HANDLER.removeCallbacks(mTimeout);
            try {
                if (mForgetBond && mScannedPen.getBondState() != BluetoothDevice.BOND_NONE) {
                    // A stale LE link key prevents a docked pen from completing pairing.
                    if (!mScannedPen.removeBond()) {
                        Log.w(LOG_TAG, "Could not remove the S Pen bond");
                        finish(R.string.spen_reset_failed);
                        return;
                    }
                    mUnbondDeadline = SystemClock.uptimeMillis() + UNBOND_TIMEOUT_MS;
                    checkBond();
                    return;
                }
            } catch (SecurityException e) {
                Log.e(LOG_TAG, "Failed to reset S Pen bond", e);
                finish(R.string.spen_reset_failed);
                return;
            }
            saveAddressAndReconnect();
        }

        private void checkBond() {
            if (mScannedPen.getBondState() == BluetoothDevice.BOND_NONE) {
                saveAddressAndReconnect();
            } else if (SystemClock.uptimeMillis() >= mUnbondDeadline) {
                Log.w(LOG_TAG, "Timed out waiting for the S Pen bond to be removed");
                finish(R.string.spen_reset_failed);
            } else {
                MAIN_HANDLER.postDelayed(mCheckBond, 200);
            }
        }

        private void saveAddressAndReconnect() {
            String address = mScannedPen.getAddress();
            try {
                mHal.setMACAddress(address);
                if (!address.equalsIgnoreCase(mHal.getMACAddress())) {
                    Log.e(LOG_TAG, "Failed to save scanned S Pen address");
                    finish(R.string.spen_reset_failed);
                    return;
                }
            } catch (RemoteException e) {
                Log.e(LOG_TAG, "Failed to save scanned S Pen address", e);
                finish(R.string.spen_reset_failed);
                return;
            }

            finish(R.string.spen_reset_connecting);
            simulateReconnection(mContext);
        }

        void finish(int result) {
            if (mFinished) {
                return;
            }
            mFinished = true;
            sResetScan = null;
            MAIN_HANDLER.removeCallbacks(mTimeout);
            MAIN_HANDLER.removeCallbacks(mCheckBond);
            try {
                mScanner.stopScan(this);
            } catch (IllegalStateException | SecurityException e) {
                Log.w(LOG_TAG, "Failed to stop S Pen scan", e);
            }
            mOnResult.accept(result);
        }
    }

    public static void simulateReconnection(Context context) {
        Intent btState = new Intent(BluetoothAdapter.ACTION_STATE_CHANGED);
        btState.setPackage(context.getPackageName());
        btState.putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF);
        context.sendBroadcastAsUser(btState, UserHandle.CURRENT);
        btState.putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON);
        context.sendBroadcastAsUser(btState, UserHandle.CURRENT);
    }
}
