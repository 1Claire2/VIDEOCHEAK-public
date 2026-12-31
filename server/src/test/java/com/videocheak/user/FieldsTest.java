package com.videocheak.user;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class FieldsTest {
    @Test void normalizedUsernameCannotEscalateThroughUnexpectedText(){
        assertEquals("alice_01",Fields.username("  ALICE_01  "));
        assertThrows(RuntimeException.class,()->Fields.username("admin;DROP TABLE"));
        assertThrows(RuntimeException.class,()->Fields.username("管理员"));
    }
    @Test void passwordRejectsControlCharactersAndBcryptTruncation(){
        assertThrows(RuntimeException.class,()->Fields.password("long-enough\nsecret"));
        assertThrows(RuntimeException.class,()->Fields.password("中".repeat(30)));
        assertEquals("a password with spaces",Fields.password("a password with spaces"));
    }
    @Test void idsRequireCanonicalPositiveDecimal(){
        assertEquals(42,Fields.id("42"));
        assertThrows(RuntimeException.class,()->Fields.id("042"));
        assertThrows(RuntimeException.class,()->Fields.id("-1"));
    }
}
