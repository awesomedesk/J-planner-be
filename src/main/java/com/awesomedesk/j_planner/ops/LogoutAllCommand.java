package com.awesomedesk.j_planner.ops;

import java.io.PrintStream;

/** 명령 logout-all (#499) — 아직 아무것도 하지 않는다 */
public final class LogoutAllCommand {

    private LogoutAllCommand() {
    }

    public static boolean requested(String[] args) {
        return false;
    }

    public static int run(String[] args, PrintStream out) {
        return -1;
    }
}
