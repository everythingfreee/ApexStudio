package com.shaheer.apexstudio.utils.Serializables;

import java.io.Serializable;

/*
 * Created by ApexStudio <apexstudio@sanaullahshaheer.dpdns.org> on March. 11, 2025
 */
public class QuickEditsItems implements Serializable {

    private boolean mEdited = false;
    private final String mName;
    private String mValue;

    public QuickEditsItems(String name, String value) {
        this.mName = name;
        this.mValue = value;
    }

    public boolean isEdited() {
        return mEdited;
    }

    public String getName() {
        return mName;
    }

    public String getValue() {
        return mValue;
    }

    public void setValue(String value) {
        mValue = value;
        mEdited = true;
    }

}