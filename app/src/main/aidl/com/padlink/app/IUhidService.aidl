package com.padlink.app;

interface IUhidService {
    void destroy() = 16777114;

    boolean openDevices() = 1;

    void writeMouse(in byte[] report) = 2;

    void writeKeyboard(in byte[] report) = 3;

    void releaseAll() = 4;

    void closeDevices() = 5;

    String getStatus() = 6;
}
