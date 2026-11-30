/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.spenactions.settings;

import android.content.Context;
import android.net.Uri;

import com.android.settingslib.drawer.CategoryKey;
import com.android.settingslib.drawer.DynamicSummary;
import com.android.settingslib.drawer.EntriesProvider;
import com.android.settingslib.drawer.EntryController;

import org.lineageos.spenactions.R;

import java.util.List;

public final class SPenStatusProvider extends EntriesProvider {
    static final Uri SUMMARY_URI = Uri.parse("content://org.lineageos.spenactions.status/"
            + METHOD_GET_DYNAMIC_SUMMARY + "/" + SettingsUtils.SPEN_BLUETOOTH_ENABLE);

    @Override
    protected List<? extends EntryController> createEntryControllers() {
        return List.of(new SummaryController(getContext()));
    }

    private static final class SummaryController extends EntryController implements DynamicSummary {
        private final Context mContext;

        SummaryController(Context context) {
            mContext = context;
        }

        @Override
        public String getKey() {
            return SettingsUtils.SPEN_BLUETOOTH_ENABLE;
        }

        @Override
        protected MetaData getMetaData() {
            return new MetaData(CategoryKey.CATEGORY_GESTURES).setTitle(R.string.settings_title);
        }

        @Override
        public String getDynamicSummary() {
            return mContext.getString(SettingsUtils.isSPenBluetoothEnabled(mContext)
                    ? R.string.spen_status_on : R.string.spen_status_off);
        }
    }
}
