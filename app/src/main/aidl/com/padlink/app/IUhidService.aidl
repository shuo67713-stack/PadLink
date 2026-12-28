package com.padlink.app;

interface IUhidService {
    void destroy() = 16777114;

    boolean openDevices() = 1;

    oneway void writeMouse(in byte[] report) = 2;

    oneway void writeKeyboard(in byte[] report) = 3;

    oneway void releaseAll() = 4;

    void closeDevices() = 5;

    String getStatus() = 6;

    String readClipboard() = 7;

    boolean writeClipboard(String text) = 8;
}
