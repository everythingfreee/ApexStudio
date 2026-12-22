package com.shaheer.apexstudio.utils.tasks;

import android.annotation.SuppressLint;
import android.app.Activity;

import com.shaheer.apexstudio.R;
import com.shaheer.apexstudio.utils.APKExplorer;
import com.shaheer.apexstudio.utils.dialogs.ProgressDialog;

import java.io.File;

import in.sunilpaulmathew.sCommon.CommonUtils.sExecutor;
import in.sunilpaulmathew.sCommon.FileUtils.sFileUtils;

/*
 * Created by ApexStudio <apexstudio@sanaullahshaheer.dpdns.org> on January 28, 2023
 */
public class DeleteFile extends sExecutor {

    private final Activity mActivity;
    private final boolean mSetSuccess;
    private final File mFile;
    private ProgressDialog mProgressDialog;

    public DeleteFile(File file, Activity activity, boolean setSuccess) {
        mFile = file;
        mActivity = activity;
        mSetSuccess = setSuccess;
    }

    @SuppressLint("StringFormatInvalid")
    @Override
    public void onPreExecute() {
        mProgressDialog = new ProgressDialog(mActivity);
        mProgressDialog.setTitle(mActivity.getString(R.string.deleting, mFile.getName()));
        mProgressDialog.setIcon(R.mipmap.ic_launcher);
        mProgressDialog.setIndeterminate(true);
        mProgressDialog.show();
    }

    @Override
    public void doInBackground() {
        sFileUtils.delete(mFile);
    }

    @Override
    public void onPostExecute() {
        try {
            mProgressDialog.dismiss();
        } catch (IllegalArgumentException ignored) {
        }
        if (mSetSuccess) {
            APKExplorer.setSuccessIntent(true, mActivity);
        }
    }

}