package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;

/**
 * ZombieBuddy entry point for PZ4CPU Multi-Core Performance Engine.
 * Invoked automatically by ZombieBuddy when loading the mod JAR.
 */
public final class Main {

    public static void main(String[] args) {
        try {
            MultiCoreEngine.get().initializeInGame();
        } catch (Throwable t) {
            System.err.println("[PZ4CPU] Initialization error (mod will remain passive/vanilla): " + t);
            t.printStackTrace(System.err);
        }
    }
}
