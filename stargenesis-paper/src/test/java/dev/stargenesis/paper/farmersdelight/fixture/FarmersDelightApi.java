package com.huidu.farmersdelight.api;

public final class FarmersDelightApi {
    public static FarmersDelightApi current = new FarmersDelightApi();
    public int version = 4;
    public boolean recipes = true;
    public boolean available = true;
    public boolean contentLoaded = true;
    public boolean folia;

    public static FarmersDelightApi get() { return current; }
    public int apiVersion() { return version; }
    public boolean hasFeature(String feature) { return recipes && "recipes".equals(feature); }
    public boolean isAvailable() { return available; }
    public boolean isContentLoaded() { return contentLoaded; }
    public boolean isFolia() { return folia; }
}
