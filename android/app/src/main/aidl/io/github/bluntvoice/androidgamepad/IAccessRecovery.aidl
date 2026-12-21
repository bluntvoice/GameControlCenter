package io.github.bluntvoice.androidgamepad;

interface IAccessRecovery {
    String recover(boolean rebind) = 0;
    void destroy() = 16777114;
}
