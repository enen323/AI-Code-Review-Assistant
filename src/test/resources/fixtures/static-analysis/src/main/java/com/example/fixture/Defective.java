package com.example.fixture;

import java.nio.charset.StandardCharsets;

/**
 * Known defects for StaticAnalysisSandboxIT: one SpotBugs bug and several
 * Checkstyle violations (missing method Javadoc, missing switch default,
 * unused import).
 */
public class Defective {

    public String read(byte[] bytes) {
        return new String(bytes);
    }

    public int select(int value) {
        switch (value) {
            case 1:
                return 1;
        }
        return 0;
    }
}
