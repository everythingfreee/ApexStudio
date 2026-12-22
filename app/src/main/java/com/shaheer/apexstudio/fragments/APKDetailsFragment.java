package com.shaheer.apexstudio.fragments;

import android.app.Activity;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.shaheer.apexstudio.R;
import com.shaheer.apexstudio.adapters.APKDetailsAdapter;
import com.shaheer.apexstudio.utils.ExternalAPKData;

import java.util.List;

import in.sunilpaulmathew.sCommon.CommonUtils.sExecutor;

/*
 * Created by ApexStudio <apexstudio@sanaullahshaheer.dpdns.org> on November 07, 2021
 */
public class APKDetailsFragment extends Fragment {

    @Nullable
    @Override
    public View onCreateView(LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View mRootView = inflater.inflate(R.layout.layout_recyclerview, container, false);

        RecyclerView mRecyclerView = mRootView.findViewById(R.id.recycler_view);
        mRecyclerView.setLayoutManager(new LinearLayoutManager(requireActivity()));
        
        new sExecutor() {
            private final Activity activity = requireActivity();
            private List<String> data;

            @Override
            public void onPreExecute() {
            }

            @Override
            public void doInBackground() {
                data = ExternalAPKData.getData(activity);
            }

            @Override
            public void onPostExecute() {
                if (!isAdded() || activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }

                mRecyclerView.setAdapter(new APKDetailsAdapter(data));
            }
        }.execute();

        return mRootView;
    }
    
}