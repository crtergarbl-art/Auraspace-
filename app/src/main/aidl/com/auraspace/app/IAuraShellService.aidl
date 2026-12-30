package com.auraspace.app;

interface IAuraShellService {
    int createVirtualDisplay(int width, int height, int densityDpi) = 1;
    void releaseVirtualDisplay() = 2;
    int getVirtualDisplayId() = 3;

    boolean launchComponent(String componentName) = 4;
    byte[] captureScreenJpeg(int quality) = 5;
    String dumpUiHierarchy() = 6;

    boolean injectTap(float x, float y, int durationMs) = 7;
    boolean injectSwipe(float x1, float y1, float x2, float y2, int durationMs) = 8;
    boolean injectText(String text) = 9;
    boolean injectKeyEvent(int keyCode) = 10;
    boolean executeElevatedAction(String op, String target) = 11;

    void destroy() = 16777114;
}
