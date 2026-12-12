/*
 * Json.java
 * (c) staktrace systems, 2026.
 * This code is BSD-licensed.
 *
 * A minimal JSON parser/writer so that JmapDownloader has no external dependencies.
 * Objects are LinkedHashMap<String, Object>, arrays are ArrayList<Object>, numbers are
 * Long (no fraction/exponent) or Double, and the rest are String, Boolean and null.
 */

import java.io.*;
import java.util.*;

public final class Json {
    private static final int MAX_DEPTH = 256;

    private final String _text;
    private int _pos;

    private Json( String text ) {
        _text = text;
    }

    public static Object parse( String text ) throws IOException {
        Json parser = new Json( text );
        Object result = parser.parseValue( 0 );
        parser.skipWhitespace();
        if (parser._pos != text.length()) {
            throw parser.error( "Unexpected trailing content" );
        }
        return result;
    }

    // Typed accessors, so that callers get a clear IOException instead of a ClassCastException
    // when a server sends something unexpected.

    @SuppressWarnings( "unchecked" )
    public static Map<String, Object> object( Object o ) throws IOException {
        if (o instanceof Map) {
            return (Map<String, Object>)o;
        }
        throw new IOException( "Expected JSON object but found " + describe( o ) );
    }

    @SuppressWarnings( "unchecked" )
    public static List<Object> array( Object o ) throws IOException {
        if (o instanceof List) {
            return (List<Object>)o;
        }
        throw new IOException( "Expected JSON array but found " + describe( o ) );
    }

    public static String string( Object o ) throws IOException {
        if (o instanceof String) {
            return (String)o;
        }
        throw new IOException( "Expected JSON string but found " + describe( o ) );
    }

    private static String describe( Object o ) {
        return (o == null) ? "null" : o.getClass().getSimpleName();
    }

    private IOException error( String message ) {
        return new IOException( "JSON parse error at offset " + _pos + ": " + message );
    }

    private void skipWhitespace() {
        while (_pos < _text.length()) {
            char c = _text.charAt( _pos );
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                break;
            }
            _pos++;
        }
    }

    private Object parseValue( int depth ) throws IOException {
        if (depth > MAX_DEPTH) {
            throw error( "Nesting too deep" );
        }
        skipWhitespace();
        if (_pos >= _text.length()) {
            throw error( "Unexpected end of input" );
        }
        char c = _text.charAt( _pos );
        switch (c) {
            case '{': return parseObject( depth );
            case '[': return parseArray( depth );
            case '"': return parseString();
            case 't': expectLiteral( "true" ); return Boolean.TRUE;
            case 'f': expectLiteral( "false" ); return Boolean.FALSE;
            case 'n': expectLiteral( "null" ); return null;
            default: return parseNumber();
        }
    }

    private void expectLiteral( String literal ) throws IOException {
        if (! _text.startsWith( literal, _pos )) {
            throw error( "Expected " + literal );
        }
        _pos += literal.length();
    }

    private Map<String, Object> parseObject( int depth ) throws IOException {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        _pos++; // '{'
        skipWhitespace();
        if (peek() == '}') {
            _pos++;
            return result;
        }
        while (true) {
            skipWhitespace();
            if (peek() != '"') {
                throw error( "Expected string key" );
            }
            String key = parseString();
            skipWhitespace();
            if (peek() != ':') {
                throw error( "Expected ':'" );
            }
            _pos++;
            result.put( key, parseValue( depth + 1 ) );
            skipWhitespace();
            char c = peek();
            _pos++;
            if (c == '}') {
                return result;
            } else if (c != ',') {
                _pos--;
                throw error( "Expected ',' or '}'" );
            }
        }
    }

    private List<Object> parseArray( int depth ) throws IOException {
        List<Object> result = new ArrayList<Object>();
        _pos++; // '['
        skipWhitespace();
        if (peek() == ']') {
            _pos++;
            return result;
        }
        while (true) {
            result.add( parseValue( depth + 1 ) );
            skipWhitespace();
            char c = peek();
            _pos++;
            if (c == ']') {
                return result;
            } else if (c != ',') {
                _pos--;
                throw error( "Expected ',' or ']'" );
            }
        }
    }

    private char peek() throws IOException {
        if (_pos >= _text.length()) {
            throw error( "Unexpected end of input" );
        }
        return _text.charAt( _pos );
    }

    private String parseString() throws IOException {
        StringBuilder sb = new StringBuilder();
        _pos++; // opening quote
        while (true) {
            char c = peek();
            _pos++;
            if (c == '"') {
                return sb.toString();
            } else if (c == '\\') {
                char e = peek();
                _pos++;
                switch (e) {
                    case '"': sb.append( '"' ); break;
                    case '\\': sb.append( '\\' ); break;
                    case '/': sb.append( '/' ); break;
                    case 'b': sb.append( '\b' ); break;
                    case 'f': sb.append( '\f' ); break;
                    case 'n': sb.append( '\n' ); break;
                    case 'r': sb.append( '\r' ); break;
                    case 't': sb.append( '\t' ); break;
                    case 'u':
                        if (_pos + 4 > _text.length()) {
                            throw error( "Truncated \\u escape" );
                        }
                        try {
                            sb.append( (char)Integer.parseInt( _text.substring( _pos, _pos + 4 ), 16 ) );
                        } catch (NumberFormatException nfe) {
                            throw error( "Invalid \\u escape" );
                        }
                        _pos += 4;
                        break;
                    default:
                        _pos--;
                        throw error( "Invalid escape" );
                }
            } else if (c < 0x20) {
                _pos--;
                throw error( "Unescaped control character in string" );
            } else {
                sb.append( c );
            }
        }
    }

    private Object parseNumber() throws IOException {
        int start = _pos;
        boolean integral = true;
        while (_pos < _text.length()) {
            char c = _text.charAt( _pos );
            if (c == '.' || c == 'e' || c == 'E') {
                integral = false;
            } else if (c != '-' && c != '+' && (c < '0' || c > '9')) {
                break;
            }
            _pos++;
        }
        String number = _text.substring( start, _pos );
        try {
            return integral ? (Object)Long.valueOf( number ) : (Object)Double.valueOf( number );
        } catch (NumberFormatException nfe) {
            _pos = start;
            throw error( "Invalid value" );
        }
    }

    public static String write( Object value ) {
        StringBuilder sb = new StringBuilder();
        write( sb, value );
        return sb.toString();
    }

    private static void write( StringBuilder sb, Object value ) {
        if (value == null) {
            sb.append( "null" );
        } else if (value instanceof String) {
            writeString( sb, (String)value );
        } else if (value instanceof Number || value instanceof Boolean) {
            sb.append( value.toString() );
        } else if (value instanceof Map) {
            sb.append( '{' );
            boolean first = true;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>)value).entrySet()) {
                if (! first) {
                    sb.append( ',' );
                }
                first = false;
                writeString( sb, (String)entry.getKey() );
                sb.append( ':' );
                write( sb, entry.getValue() );
            }
            sb.append( '}' );
        } else if (value instanceof Collection) {
            sb.append( '[' );
            boolean first = true;
            for (Object item : (Collection<?>)value) {
                if (! first) {
                    sb.append( ',' );
                }
                first = false;
                write( sb, item );
            }
            sb.append( ']' );
        } else {
            throw new IllegalArgumentException( "Cannot serialize " + value.getClass() );
        }
    }

    private static void writeString( StringBuilder sb, String s ) {
        sb.append( '"' );
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt( i );
            switch (c) {
                case '"': sb.append( "\\\"" ); break;
                case '\\': sb.append( "\\\\" ); break;
                case '\n': sb.append( "\\n" ); break;
                case '\r': sb.append( "\\r" ); break;
                case '\t': sb.append( "\\t" ); break;
                default:
                    if (c < 0x20) {
                        sb.append( String.format( "\\u%04x", (int)c ) );
                    } else {
                        sb.append( c );
                    }
            }
        }
        sb.append( '"' );
    }
}
