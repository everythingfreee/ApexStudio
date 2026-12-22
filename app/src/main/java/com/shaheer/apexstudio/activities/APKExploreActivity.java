package com.shaheer.apexstudio.activities;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.appcompat.widget.AppCompatImageButton;
import androidx.appcompat.widget.AppCompatImageView;

import com.shaheer.apexstudio.R;
import com.shaheer.apexstudio.fragments.APKExplorerFragment;
import com.shaheer.apexstudio.fragments.ExploredInfoFragment;
import com.shaheer.apexstudio.fragments.StringViewFragment;
import com.shaheer.apexstudio.utils.APKEditorUtils;
import com.shaheer.apexstudio.utils.APKExplorer;
import com.shaheer.apexstudio.utils.dialogs.FileActionDialog;
import com.shaheer.apexstudio.utils.tasks.SignAPK;
import com.google.android.material.textview.MaterialTextView;

import java.io.File;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import in.sunilpaulmathew.sCommon.CommonUtils.sCommonUtils;
import in.sunilpaulmathew.sCommon.Dialog.sSingleItemDialog;
import in.sunilpaulmathew.sCommon.FileUtils.sFileUtils;
import navView.NavView;
import navView.serializables.NavViewEntry;

/*
 * Created by ApexStudio <apexstudio@sanaullahshaheer.dpdns.org> on March 04, 2021
 */
public class APKExploreActivity extends BaseActivity {

    public static final String BACKUP_PATH_INTENT = "backup_path";

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_apkexplorer, R.id.layout_root);

        AppCompatImageButton mBuild = findViewById(R.id.build);
        AppCompatImageView mApplicationIcon = findViewById(R.id.app_image);
        NavView mNavView = findViewById(R.id.nav_view);
        MaterialTextView mApplicationName = findViewById(R.id.app_title);
        MaterialTextView mPackageName = findViewById(R.id.package_id);

        String mBackupFilePath = getIntent().getStringExtra(BACKUP_PATH_INTENT);
        File mRootFile = new File(Objects.requireNonNull(mBackupFilePath).replace("/.ApSBackup/appData", ""));
        if (APKExplorer.getAppIcon(mBackupFilePath) != null) {
            mApplicationIcon.setImageBitmap(APKExplorer.getAppIcon(mBackupFilePath));
        }
        mApplicationName.setText(APKExplorer.getAppName(mBackupFilePath));
        mPackageName.setText(APKExplorer.getPackageName(mBackupFilePath));
        mPackageName.setVisibility(View.VISIBLE);

        if (APKEditorUtils.isFullVersion(this)) {
            mBuild.setVisibility(View.VISIBLE);
        }

        mBuild.setOnClickListener(v -> new FileActionDialog(mApplicationIcon.getDrawable(), getString(R.string.save_apk_message), this) {
            @Override
            public void onPositiveAction() {
                if (!sCommonUtils.getBoolean("firstSigning", false, APKExploreActivity.this)) {
                    new sSingleItemDialog(0, null, new String[] {
                            getString(R.string.signing_default),
                            getString(R.string.signing_custom)
                    }, APKExploreActivity.this) {

                        @Override
                        public void onItemSelected(int itemPosition) {
                            sCommonUtils.saveBoolean("firstSigning", true, APKExploreActivity.this);
                            if (itemPosition == 0) {
                                new SignAPK(mRootFile, APKExploreActivity.this).execute();
                            } else {
                                Intent signing = new Intent(APKExploreActivity.this, APKSignActivity.class);
                                startActivity(signing);
                            }
                        }
                    }.show();
                } else {
                    new SignAPK(mRootFile, APKExploreActivity.this).execute();
                }
            }
        });

        List<NavViewEntry> data = new CopyOnWriteArrayList<>();
        data.add(new NavViewEntry(() -> ExploredInfoFragment.newInstance(mBackupFilePath), R.drawable.ic_info));
        data.add(new NavViewEntry(() -> APKExplorerFragment.newInstance(mBackupFilePath, mPackageName.getText().toString().trim()), R.drawable.ic_folder));
        if (sFileUtils.exist(mBackupFilePath.replace("/.ApSBackup/appData", "/resources.arsc"))) {
            data.add(new NavViewEntry(() -> StringViewFragment.newInstance(mBackupFilePath), R.drawable.ic_string));
        }

        mNavView.setNavigationItems(data);

        mNavView.setOnItemSelectedListener((fragment, position) -> getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.fragment_container, fragment)
                .commit()
        );

        if (savedInstanceState == null) {
            getSupportFragmentManager().beginTransaction().replace(R.id.fragment_container,
                    ExploredInfoFragment.newInstance(mBackupFilePath)).commit();
        }
    }

}