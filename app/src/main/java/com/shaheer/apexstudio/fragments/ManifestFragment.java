package com.shaheer.apexstudio.fragments;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.apk.axml.APKParser;
import com.shaheer.apexstudio.R;
import com.shaheer.apexstudio.adapters.TextViewAdapter;
import com.shaheer.apexstudio.utils.APKExplorer;

/*
 * Created by ApexStudio <apexstudio@sanaullahshaheer.dpdns.org> on November 07, 2021
 */
public class ManifestFragment extends Fragment {

    @Nullable
    @Override
    public View onCreateView(LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View mRootView = inflater.inflate(R.layout.layout_recyclerview, container, false);

        RecyclerView mRecyclerView = mRootView.findViewById(R.id.recycler_view);
        mRecyclerView.setLayoutManager(new LinearLayoutManager(requireActivity()));

        APKParser mAPKParser = new APKParser();

        if (mAPKParser.getManifest() != null) {
            try {
                mRecyclerView.setAdapter(new TextViewAdapter(APKExplorer.getTextViewData(mAPKParser.getManifestAsString(), null, true, requireActivity()), null));
            } catch (Exception ignored) {
            }
        }

        return mRootView;
    }
    
}