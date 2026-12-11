/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.spenactions;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.ServiceSpecificException;
import android.os.SystemClock;
import android.util.Log;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;

import vendor.samsung.hardware.spen.ISPen;

final class DockedSPenReset extends ScanCallback {
    private static final String TAG = "SPenActions/DockedSPenReset";
    private static final int SAMSUNG_COMPANY_ID = 0x0075;
    private static final byte[] STICKY_S_PEN_DATA = {0x01, 'S', 'P', 'E', 'N', '0', '2'};
    private static final long DOCK_TIMEOUT_MS = 60_000;
    private static final long WAKE_LOCK_TIMEOUT_MS = 180_000;
    private static final long RELEASE_TIMEOUT_MS = 10_000;
    private static final long POLL_MS = 250;
    private static final long HARD_RESET_MS = 45_000;
    private static final long COMMAND_INTERVAL_MS = 600;
    private static final long RESET_PULSE_DELAY_MS = 700;
    private static final long RESET_SETTLE_MS = 5_000;
    private static final long SCAN_TIMEOUT_MS = 30_000;
    private static final long SCAN_START_DELAY_MS = 350;
    private static final long PHASE_MS = 800;
    private static final long DISCHARGE_SETTLE_MS = 700;
    private static final int MIN_CYCLES = 4;
    private static final int MIN_CHARGING_MATCHES = 3;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter mAdapter;
    private final BluetoothLeScanner mScanner;
    private final ISPen mHal;
    private final PowerManager.WakeLock mWakeLock;
    private final boolean mForgetBond;
    private final IntConsumer mOnProgress;
    private final IntConsumer mOnResult;
    private final Set<BluetoothDevice> mPhaseDevices = new HashSet<>();
    private final Set<BluetoothDevice> mSeenWhileOff = new HashSet<>();
    private final Map<BluetoothDevice, Integer> mSeenWhileCharging = new HashMap<>();
    private final Runnable mScanTimeout = this::onScanTimeout;

    private boolean mFinished;
    private boolean mWaitingForDock = true;
    private boolean mReportedWaitingForDock;
    private boolean mScanning;
    private boolean mChangedCharging;
    private boolean mChargingPhase;
    private long mPhaseStartNs = Long.MAX_VALUE;
    private int mCompletedCycles;

    DockedSPenReset(BluetoothAdapter adapter, BluetoothLeScanner scanner, ISPen hal,
            PowerManager powerManager, boolean forgetBond, IntConsumer onProgress,
            IntConsumer onResult) {
        mAdapter = adapter;
        mScanner = scanner;
        mHal = hal;
        mWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG);
        mForgetBond = forgetBond;
        mOnProgress = onProgress;
        mOnResult = onResult;
    }

    void start() {
        long deadline = SystemClock.uptimeMillis() + DOCK_TIMEOUT_MS;
        runStep(() -> {
            mWakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
            checkDock(deadline);
        });
    }

    void cancel() {
        finish(R.string.spen_reset_cancelled);
    }

    private void checkDock(long deadline) throws RemoteException {
        boolean docked = mHal.isPenDocked();
        if (mWaitingForDock) {
            if (docked) {
                mWaitingForDock = false;
                mOnProgress.accept(R.string.spen_reset_preparing);
                prepareReset();
            } else if (SystemClock.uptimeMillis() >= deadline) {
                finish(R.string.spen_reset_not_found);
            } else if (!mReportedWaitingForDock) {
                mReportedWaitingForDock = true;
                mOnProgress.accept(R.string.spen_reset_waiting_for_dock);
            }
        } else if (!docked) {
            Log.i(TAG, "S Pen removed during reset");
            finish(R.string.spen_reset_not_found);
        }
        after(POLL_MS, () -> checkDock(deadline));
    }

    private void prepareReset() throws RemoteException {
        String address = mHal.getMACAddress();
        if (BluetoothAdapter.checkBluetoothAddress(address)
                && !"00:00:00:00:00:00".equals(address)) {
            releasePen(mAdapter.getRemoteDevice(address), this::hardReset);
        } else {
            hardReset();
        }
    }

    private void releasePen(BluetoothDevice pen, Step next) throws RemoteException {
        if (mForgetBond && pen.getBondState() != BluetoothDevice.BOND_NONE && !pen.removeBond()) {
            Log.w(TAG, "Could not remove the S Pen bond");
            finish(R.string.spen_reset_failed);
            return;
        }
        waitForRelease(pen, SystemClock.uptimeMillis() + RELEASE_TIMEOUT_MS, next);
    }

    private void waitForRelease(BluetoothDevice pen, long deadline, Step next)
            throws RemoteException {
        if (!pen.isConnected(BluetoothDevice.TRANSPORT_LE)
                && (!mForgetBond || pen.getBondState() == BluetoothDevice.BOND_NONE)) {
            next.run();
        } else if (SystemClock.uptimeMillis() >= deadline) {
            Log.w(TAG, "Timed out waiting for the old S Pen link or bond to be released");
            finish(R.string.spen_reset_failed);
        } else {
            after(POLL_MS, () -> waitForRelease(pen, deadline, next));
        }
    }

    private void hardReset() throws RemoteException {
        Log.i(TAG, "Starting Wacom hard reset");
        charge(ISPen.BLE_CHARGE_START);
        after(RESET_PULSE_DELAY_MS, () -> {
            charge(ISPen.BLE_CHARGE_RESET);
            after(HARD_RESET_MS - RESET_PULSE_DELAY_MS, this::prepareScan);
        });
    }

    private void prepareScan() throws RemoteException {
        charge(ISPen.BLE_CHARGE_KEEP_OFF);
        after(COMMAND_INTERVAL_MS, () -> {
            charge(ISPen.BLE_CHARGE_START);
            after(RESET_PULSE_DELAY_MS, () -> {
                charge(ISPen.BLE_CHARGE_RESET);
                after(RESET_SETTLE_MS, () -> {
                    charge(ISPen.BLE_CHARGE_KEEP_OFF);
                    after(COMMAND_INTERVAL_MS, this::startScan);
                });
            });
        });
    }

    private void startScan() {
        ScanFilter filter = new ScanFilter.Builder()
                .setManufacturerData(SAMSUNG_COMPANY_ID, STICKY_S_PEN_DATA)
                .build();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                // The pen advertises the manufacturer data without a scan response.
                .setScanType(ScanSettings.SCAN_TYPE_PASSIVE)
                .build();
        mScanner.startScan(List.of(filter), settings, this);
        mScanning = true;
        mOnProgress.accept(R.string.spen_reset_searching);
        Log.i(TAG, "Scanning for docked S Pen with Samsung manufacturer data");
        mHandler.postDelayed(mScanTimeout, SCAN_TIMEOUT_MS);
        after(SCAN_START_DELAY_MS, () -> startPhase(true));
    }

    private void onScanTimeout() {
        Log.i(TAG, "Docked S Pen scan timed out after " + mCompletedCycles
                + " cycles, devices seen while charging: " + mSeenWhileCharging.size());
        finish(R.string.spen_reset_not_found);
    }

    private void startPhase(boolean charging) throws RemoteException {
        mChargingPhase = charging;
        mPhaseDevices.clear();
        mPhaseStartNs = SystemClock.elapsedRealtimeNanos();
        charge(charging ? ISPen.BLE_CHARGE_START : ISPen.BLE_CHARGE_KEEP_OFF);
        after(charging ? PHASE_MS : PHASE_MS + DISCHARGE_SETTLE_MS, this::endPhase);
    }

    @Override
    public void onScanResult(int callbackType, ScanResult result) {
        long elapsedNs = result.getTimestampNanos() - mPhaseStartNs;
        long settleNs = mChargingPhase ? 0 : DISCHARGE_SETTLE_MS * 1_000_000;
        if (mScanning && elapsedNs >= settleNs) {
            mPhaseDevices.add(result.getDevice());
        }
    }

    @Override
    public void onScanFailed(int errorCode) {
        if (!mScanning || mFinished) {
            return;
        }
        Log.e(TAG, "S Pen manufacturer scan failed: " + errorCode);
        finish(R.string.spen_reset_failed);
    }

    private void endPhase() throws RemoteException {
        if (mChargingPhase) {
            for (BluetoothDevice pen : mPhaseDevices) {
                mSeenWhileCharging.merge(pen, 1, Integer::sum);
            }
            startPhase(false);
            return;
        }

        mSeenWhileOff.addAll(mPhaseDevices);
        mCompletedCycles++;
        BluetoothDevice pen = findDockedPen();
        if (pen == null) {
            startPhase(true);
        } else {
            Log.i(TAG, "Identified docked S Pen after " + mCompletedCycles + " cycles");
            stopScan();
            releasePen(pen, () -> saveAddress(pen));
        }
    }

    private BluetoothDevice findDockedPen() {
        if (mCompletedCycles < MIN_CYCLES) {
            return null;
        }
        BluetoothDevice candidate = null;
        for (Map.Entry<BluetoothDevice, Integer> entry : mSeenWhileCharging.entrySet()) {
            BluetoothDevice pen = entry.getKey();
            if (entry.getValue() < MIN_CHARGING_MATCHES || mSeenWhileOff.contains(pen)) {
                continue;
            }
            if (candidate != null) {
                return null;
            }
            candidate = pen;
        }
        return candidate;
    }

    private void saveAddress(BluetoothDevice pen) throws RemoteException {
        charge(ISPen.BLE_CHARGE_START);
        mChangedCharging = false;
        String address = pen.getAddress();
        mHal.setMACAddress(address);
        if (address.equalsIgnoreCase(mHal.getMACAddress())) {
            finish(R.string.spen_reset_connecting);
        } else {
            Log.e(TAG, "Could not save the docked S Pen address");
            finish(R.string.spen_reset_failed);
        }
    }

    private void charge(int command) throws RemoteException {
        mChangedCharging = true;
        mHal.writeBleChargeCommand(command);
    }

    private void stopScan() {
        if (!mScanning) {
            return;
        }
        mScanning = false;
        mHandler.removeCallbacks(mScanTimeout);
        try {
            mScanner.stopScan(this);
        } catch (IllegalStateException | SecurityException e) {
            Log.w(TAG, "Could not stop the S Pen scan", e);
        }
    }

    private void finish(int result) {
        if (mFinished) {
            return;
        }
        mFinished = true;
        mHandler.removeCallbacksAndMessages(null);
        stopScan();
        if (mChangedCharging && result != R.string.spen_reset_cancelled
                && result != R.string.spen_reset_bluetooth_off) {
            try {
                mHal.writeBleChargeCommand(ISPen.BLE_CHARGE_START);
            } catch (RemoteException | ServiceSpecificException e) {
                Log.w(TAG, "Could not restore S Pen charging", e);
            }
        }
        if (mWakeLock.isHeld()) {
            mWakeLock.release();
        }
        mOnResult.accept(result);
    }

    private void after(long delayMs, Step step) {
        if (!mFinished) {
            mHandler.postDelayed(() -> runStep(step), delayMs);
        }
    }

    private void runStep(Step step) {
        if (mFinished) {
            return;
        }
        if (!mAdapter.isEnabled()) {
            finish(R.string.spen_reset_bluetooth_off);
            return;
        }
        try {
            step.run();
        } catch (RemoteException | ServiceSpecificException | SecurityException
                | IllegalStateException e) {
            Log.e(TAG, "Docked S Pen reset failed", e);
            finish(R.string.spen_reset_failed);
        }
    }

    private interface Step {
        void run() throws RemoteException;
    }
}
