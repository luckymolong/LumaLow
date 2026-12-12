package com.lumalow.brightness;

interface IShizukuBacklightService {
    String execute(String command) = 1;
    void destroy() = 16777114;
}
