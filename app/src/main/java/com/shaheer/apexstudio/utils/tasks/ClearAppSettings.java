package com.shaheer.apexstudio.utils.tasks;

import android.app.Activity;

import com.shaheer.apexstudio.R;
import com.shaheer.apexstudio.utils.APKEditorUtils;
import com.shaheer.apexstudio.utils.AppSettings;
import com.shaheer.apexstudio.utils.KeyPair;
import com.shaheer.apexstudio.utils.dialogs.ProgressDialog;

import in.sunilpaulmathew.sCommon.CommonUtils.sExecutor;
import in.sunilpaulmathew.sCommon.FileUtils.sFileUtils;

/*
 * Created by ApexStudio <apexstudio@sanaullahshaheer.dpdns.org> on January 28, 2023
 */
public class ClearAppSettings extends sExecutor {

    private final Activity mActivity;
    private ProgressDialog mProgressDialog;

    public ClearAppSettings(Activity activity) {
        mActivity = activity;
    }

    @Override
    public void onPreExecute() {
        mProgressDialog = new ProgressDialog(mActivity);
        mProgressDialog.setTitle(mActivity.getString(R.string.clearing_cache_message));
        mProgressDialog.setIcon(R.mipmap.ic_launcher);
        mProgressDialog.setIndeterminate(true);
        mProgressDialog.show();
    }

    @Override
    public void doInBackground() {
        sFileUtils.delete(mActivity.getCacheDir());
        sFileUtils.delete(mActivity.getFilesDir());
        if (APKEditorUtils.isFullVersion(mActivity) && AppSettings.isCustomKey(mActivity)) {
            KeyPair.reset(mActivity);
        }
    }

    @Override
    public void onPostExecute() {
        try {
            mProgressDialog.dismiss();
        } catch (IllegalArgumentException ignored) {
        }
        mActivity.finish();
    }

}