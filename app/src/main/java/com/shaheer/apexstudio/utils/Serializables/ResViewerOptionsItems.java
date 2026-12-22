package com.shaheer.apexstudio.utils.Serializables;

import java.io.Serializable;

/*
 * Created by ApexStudio <apexstudio@sanaullahshaheer.dpdns.org> on July 13, 2026
 */
public class ResViewerOptionsItems implements Serializable {

    private final int id;
    private final String title;

    public ResViewerOptionsItems(int id, String title) {
        this.id = id;
        this.title = title;
    }

    public int getId() {
        return this.id;
    }

    public String getTitle() {
        return this.title;
    }

}