package com.shaheer.apexstudio.activities;

import android.content.Intent;
import android.os.Bundle;

import com.shaheer.apexstudio.MainActivity;
import com.shaheer.apexstudio.R;
import com.google.android.material.button.MaterialButton;

import in.sunilpaulmathew.sCommon.CommonUtils.sCommonUtils;

/*
 * Created by ApexStudio <apexstudio@sanaullahshaheer.dpdns.org> on March 04, 2021
 */
public class StartActivity extends BaseActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_start, R.id.layout_root);

        MaterialButton mStart = findViewById(R.id.start);

        mStart.setOnClickListener(v -> {
            sCommonUtils.saveBoolean("welcome_message", true, this);
            Intent intent = new Intent(this, MainActivity.class);
            startActivity(intent);
            finish();
        });
    }

}