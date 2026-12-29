package com.padlink.app;

interface IDisplayInput {
    void destroy() = 16777114;
    boolean attach(int displayId, String displayName) = 1;
    boolean enter() = 2;
    boolean pointer(float x, float y, int buttons, float hScroll, float vScroll, int meta) = 3;
    boolean key(int action, int code, int repeat, int meta) = 4;
    void release() = 5;
    boolean moveTask(String packageName, boolean restore) = 6;
}
