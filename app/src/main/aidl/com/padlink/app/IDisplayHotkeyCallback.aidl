package com.padlink.app;

interface IDisplayHotkeyCallback {
    oneway void onHotkey(int action) = 1;
}
