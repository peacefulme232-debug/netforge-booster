package com.netforge.booster.turbo;

interface IShellService {
    void destroy() = 16777114;
    String runCommand(String command, int timeoutSec) = 1;
}
