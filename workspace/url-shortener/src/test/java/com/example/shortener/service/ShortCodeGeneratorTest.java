package com.example.shortener.service;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShortCodeGeneratorTest {
    private static final String BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    @Test
    void generatesTenCharacterBase62Codes() {
        ShortCodeGenerator generator = new ShortCodeGenerator();

        for (int i = 0; i < 100; i++) {
            String code = generator.generate();
            assertNotNull(code);
            assertEquals(10, code.length());
            assertTrue(code.chars().allMatch(character -> BASE62.indexOf(character) >= 0),
                    "Generated code must contain only Base62 characters");
        }
    }

    @Test
    void generatesDistinctCodesAcrossRepeatedCalls() {
        ShortCodeGenerator generator = new ShortCodeGenerator();
        Set<String> codes = new HashSet<>();

        for (int i = 0; i < 1_000; i++) {
            codes.add(generator.generate());
        }

        // Random collisions are theoretically possible; this threshold detects a broken or constant generator
        // without requiring probabilistic uniqueness as an absolute guarantee.
        assertTrue(codes.size() > 990, "Generator produced too many duplicate codes");
        assertFalse(codes.contains(null));
    }
}
