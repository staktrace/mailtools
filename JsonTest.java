/*
 * JsonTest.java
 * (c) staktrace systems, 2026.
 * This code is BSD-licensed.
 *
 * Run with: java JsonTest
 */

import java.io.*;
import java.util.*;

public class JsonTest {
    private static int _failures = 0;

    static void check( boolean condition, String message ) {
        if (! condition) {
            _failures++;
            System.err.println( "FAIL: " + message );
        }
    }

    static void checkEquals( Object expected, Object actual, String message ) {
        check( Objects.equals( expected, actual ), message + " (expected <" + expected + "> but got <" + actual + ">)" );
    }

    static void checkRejects( String text ) {
        try {
            Json.parse( text );
            check( false, "should have rejected: " + text );
        } catch (IOException expected) {
        }
    }

    static void testParse() throws IOException {
        Map<String, Object> o = Json.object( Json.parse( " {\"a\": [1, -2, 3.5, 1e2, true, false, null, \"x\"], \"b\": {}, \"c\": []} " ) );
        List<Object> a = Json.array( o.get( "a" ) );
        checkEquals( Long.valueOf( 1 ), a.get( 0 ), "integer" );
        checkEquals( Long.valueOf( -2 ), a.get( 1 ), "negative integer" );
        checkEquals( Double.valueOf( 3.5 ), a.get( 2 ), "fraction" );
        checkEquals( Double.valueOf( 100 ), a.get( 3 ), "exponent" );
        checkEquals( Boolean.TRUE, a.get( 4 ), "true" );
        checkEquals( Boolean.FALSE, a.get( 5 ), "false" );
        check( a.get( 6 ) == null && a.size() == 8, "null element is kept" );
        checkEquals( "x", a.get( 7 ), "string element" );
        check( Json.object( o.get( "b" ) ).isEmpty(), "empty object" );
        check( Json.array( o.get( "c" ) ).isEmpty(), "empty array" );
        checkEquals( Arrays.asList( "a", "b", "c" ), new ArrayList<String>( o.keySet() ), "key order is preserved" );
    }

    static void testStrings() throws IOException {
        checkEquals( "a\"b\\c/d\b\f\n\r\t", Json.parse( "\"a\\\"b\\\\c\\/d\\b\\f\\n\\r\\t\"" ), "simple escapes" );
        checkEquals( "caf\u00e9 \u2603", Json.parse( "\"caf\\u00e9 \\u2603\"" ), "unicode escapes" );
        checkEquals( "\ud83d\ude00", Json.parse( "\"\\ud83d\\ude00\"" ), "surrogate pair" );
        checkEquals( "na\u00efve", Json.parse( "\"na\u00efve\"" ), "raw non-ASCII" );
    }

    static void testRejects() {
        checkRejects( "" );
        checkRejects( "{" );
        checkRejects( "[1,]x" );
        checkRejects( "{\"a\" 1}" );
        checkRejects( "{\"a\":1,}" );
        checkRejects( "\"unterminated" );
        checkRejects( "\"bad\\q\"" );
        checkRejects( "\"bad\\u12\"" );
        checkRejects( "\"raw\nnewline\"" );
        checkRejects( "tru" );
        checkRejects( "1 2" );
        checkRejects( "-" );
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 100000; i++) {
            deep.append( '[' );
        }
        checkRejects( deep.toString() );
    }

    static void testWrite() throws IOException {
        Map<String, Object> o = new LinkedHashMap<String, Object>();
        o.put( "s", "quote\" backslash\\ newline\n tab\t ctl\u0001" );
        o.put( "n", Long.valueOf( 42 ) );
        o.put( "b", Boolean.TRUE );
        o.put( "z", null );
        o.put( "l", Arrays.asList( "x", Integer.valueOf( 1 ) ) );
        Map<String, Object> inner = new LinkedHashMap<String, Object>();
        inner.put( "k", "v" );
        o.put( "o", inner );
        String text = Json.write( o );
        checkEquals( "{\"s\":\"quote\\\" backslash\\\\ newline\\n tab\\t ctl\\u0001\",\"n\":42,\"b\":true,\"z\":null,\"l\":[\"x\",1],\"o\":{\"k\":\"v\"}}", text, "serialized form" );
        Map<String, Object> roundTrip = Json.object( Json.parse( text ) );
        checkEquals( o.get( "s" ), roundTrip.get( "s" ), "string round trips" );
        checkEquals( inner, roundTrip.get( "o" ), "nested object round trips" );
    }

    static void testAccessors() {
        try {
            Json.string( Long.valueOf( 1 ) );
            check( false, "string() should reject a number" );
        } catch (IOException expected) {
        }
        try {
            Json.object( null );
            check( false, "object() should reject null" );
        } catch (IOException expected) {
        }
    }

    public static void main( String[] args ) throws Exception {
        testParse();
        testStrings();
        testRejects();
        testWrite();
        testAccessors();
        if (_failures > 0) {
            System.err.println( _failures + " check(s) failed" );
            System.exit( 1 );
        }
        System.out.println( "JsonTest: all checks passed" );
    }
}
