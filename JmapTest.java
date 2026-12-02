/*
 * JmapTest.java
 * (c) staktrace systems, 2026.
 * This code is BSD-licensed.
 *
 * Tests JmapClient and JmapDownloader against a tiny in-process mock JMAP server.
 * Run with: java JmapTest
 */

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class JmapTest {
    static final String TOKEN = "test-token-123";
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

    static class MockEmail {
        String id;
        String receivedAt;
        String blobId;
        Set<String> mailboxIds = new LinkedHashSet<String>();
        byte[] raw;
    }

    // Serves just enough of JMAP: the session, Mailbox/get, Email/query, Email/get, Email/set and
    // blob downloads. Email/query returns at most maxPage ids per call, to exercise paging.
    static class MockServer {
        final HttpServer http;
        final String base;
        final List<Map<String, Object>> mailboxes = new ArrayList<Map<String, Object>>();
        final Map<String, MockEmail> emails = new LinkedHashMap<String, MockEmail>();
        final List<String> methodsCalled = new ArrayList<String>();
        final List<Map<String, Object>> setRequests = new ArrayList<Map<String, Object>>();
        final Set<String> failDownloads = new HashSet<String>();
        int maxPage = 2;
        int unauthorized = 0;

        MockServer() throws IOException {
            http = HttpServer.create( new InetSocketAddress( InetAddress.getLoopbackAddress(), 0 ), 0 );
            base = "http://127.0.0.1:" + http.getAddress().getPort();
            http.createContext( "/session", ex -> handle( ex, this::session ) );
            http.createContext( "/api", ex -> handle( ex, this::api ) );
            http.createContext( "/dl/", ex -> handle( ex, this::download ) );
            http.start();
        }

        interface Handler {
            void run( HttpExchange ex ) throws Exception;
        }

        void handle( HttpExchange ex, Handler handler ) throws IOException {
            try {
                if (! ("Bearer " + TOKEN).equals( ex.getRequestHeaders().getFirst( "Authorization" ) )) {
                    unauthorized++;
                    reply( ex, 401, "text/plain", "nope".getBytes() );
                    return;
                }
                handler.run( ex );
            } catch (Exception e) {
                e.printStackTrace();
                reply( ex, 500, "text/plain", String.valueOf( e ).getBytes() );
            } finally {
                ex.close();
            }
        }

        void reply( HttpExchange ex, int status, String type, byte[] body ) throws IOException {
            ex.getResponseHeaders().set( "Content-Type", type );
            ex.sendResponseHeaders( status, body.length == 0 ? -1 : body.length );
            if (body.length > 0) {
                ex.getResponseBody().write( body );
            }
        }

        void session( HttpExchange ex ) throws Exception {
            Map<String, Object> s = new LinkedHashMap<String, Object>();
            s.put( "apiUrl", base + "/api" );
            s.put( "downloadUrl", base + "/dl/{accountId}/{blobId}/{name}?type={type}" );
            Map<String, Object> primary = new LinkedHashMap<String, Object>();
            primary.put( JmapClient.MAIL, "u123" );
            s.put( "primaryAccounts", primary );
            Map<String, Object> accounts = new LinkedHashMap<String, Object>();
            accounts.put( "u123", new LinkedHashMap<String, Object>() );
            s.put( "accounts", accounts );
            reply( ex, 200, "application/json", Json.write( s ).getBytes( StandardCharsets.UTF_8 ) );
        }

        void api( HttpExchange ex ) throws Exception {
            Map<String, Object> req = Json.object( Json.parse( new String( ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8 ) ) );
            List<Object> call = Json.array( Json.array( req.get( "methodCalls" ) ).get( 0 ) );
            String method = Json.string( call.get( 0 ) );
            Map<String, Object> args = Json.object( call.get( 1 ) );
            synchronized (this) {
                methodsCalled.add( method );
            }
            check( "u123".equals( args.get( "accountId" ) ), "accountId is sent with every call" );
            Map<String, Object> result = new LinkedHashMap<String, Object>();
            switch (method) {
                case "Mailbox/get": result.put( "list", mailboxes ); break;
                case "Email/query": query( args, result ); break;
                case "Email/get": get( args, result ); break;
                case "Email/set": set( args, result ); break;
                default:
                    result.put( "type", "unknownMethod" );
                    method = "error";
            }
            List<Object> resp = Arrays.asList( method, result, call.get( 2 ) );
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put( "methodResponses", Arrays.asList( (Object)resp ) );
            reply( ex, 200, "application/json", Json.write( out ).getBytes( StandardCharsets.UTF_8 ) );
        }

        void query( Map<String, Object> args, Map<String, Object> result ) throws IOException {
            String mailbox = Json.string( Json.object( args.get( "filter" ) ).get( "inMailbox" ) );
            Map<String, Object> sort = Json.object( Json.array( args.get( "sort" ) ).get( 0 ) );
            check( "receivedAt".equals( sort.get( "property" ) ) && Boolean.TRUE.equals( sort.get( "isAscending" ) ), "query sorts oldest first" );
            List<MockEmail> matching = new ArrayList<MockEmail>();
            for (MockEmail e : emails.values()) {
                if (e.mailboxIds.contains( mailbox )) {
                    matching.add( e );
                }
            }
            Collections.sort( matching, (a, b) -> a.receivedAt.compareTo( b.receivedAt ) );
            int position = ((Long)args.get( "position" )).intValue();
            int limit = Math.min( ((Long)args.get( "limit" )).intValue(), maxPage );
            List<String> ids = new ArrayList<String>();
            for (int i = position; i < matching.size() && ids.size() < limit; i++) {
                ids.add( matching.get( i ).id );
            }
            result.put( "ids", ids );
            result.put( "position", Long.valueOf( position ) );
        }

        void get( Map<String, Object> args, Map<String, Object> result ) throws IOException {
            List<Object> list = new ArrayList<Object>();
            List<Object> notFound = new ArrayList<Object>();
            for (Object id : Json.array( args.get( "ids" ) )) {
                MockEmail e = emails.get( id );
                if (e == null) {
                    notFound.add( id );
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put( "id", e.id );
                m.put( "receivedAt", e.receivedAt );
                m.put( "blobId", e.blobId );
                Map<String, Object> boxes = new LinkedHashMap<String, Object>();
                for (String b : e.mailboxIds) {
                    boxes.put( b, Boolean.TRUE );
                }
                m.put( "mailboxIds", boxes );
                list.add( m );
            }
            result.put( "list", list );
            result.put( "notFound", notFound );
        }

        void set( Map<String, Object> args, Map<String, Object> result ) throws IOException {
            setRequests.add( args );
            Map<String, Object> notUpdated = new LinkedHashMap<String, Object>();
            for (Map.Entry<String, Object> entry : Json.object( args.get( "update" ) ).entrySet()) {
                MockEmail e = emails.get( entry.getKey() );
                for (Map.Entry<String, Object> patch : Json.object( entry.getValue() ).entrySet()) {
                    if (patch.getKey().equals( "mailboxIds" )) {
                        e.mailboxIds = new LinkedHashSet<String>( Json.object( patch.getValue() ).keySet() );
                    } else if (patch.getKey().startsWith( "mailboxIds/" ) && patch.getValue() == null) {
                        e.mailboxIds.remove( patch.getKey().substring( "mailboxIds/".length() ) );
                    } else {
                        Map<String, Object> err = new LinkedHashMap<String, Object>();
                        err.put( "type", "invalidPatch" );
                        notUpdated.put( entry.getKey(), err );
                    }
                }
            }
            result.put( "updated", new LinkedHashMap<String, Object>() );
            result.put( "notUpdated", notUpdated );
        }

        void download( HttpExchange ex ) throws Exception {
            String[] parts = ex.getRequestURI().getPath().split( "/" );
            // "", "dl", account, blob, name
            check( parts.length == 5 && parts[ 2 ].equals( "u123" ), "download URL has the account and blob filled in: " + ex.getRequestURI() );
            check( "type=message%2Frfc822".equals( ex.getRequestURI().getRawQuery() ), "download type is message/rfc822: " + ex.getRequestURI() );
            for (MockEmail e : emails.values()) {
                if (e.blobId.equals( parts[ 3 ] )) {
                    if (failDownloads.contains( e.id )) {
                        reply( ex, 500, "text/plain", "boom".getBytes() );
                    } else {
                        reply( ex, 200, "message/rfc822", e.raw );
                    }
                    return;
                }
            }
            reply( ex, 404, "text/plain", "no such blob".getBytes() );
        }

        Map<String, Object> mailbox( String id, String name, String role, String parent ) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put( "id", id );
            m.put( "name", name );
            m.put( "role", role );
            m.put( "parentId", parent );
            mailboxes.add( m );
            return m;
        }

        MockEmail email( String id, String receivedAt, String body, String... boxes ) {
            MockEmail e = new MockEmail();
            e.id = id;
            e.receivedAt = receivedAt;
            e.blobId = "B" + id;
            e.mailboxIds.addAll( Arrays.asList( boxes ) );
            // CRLF and a non-UTF-8 byte, to make sure the message is written out untouched
            e.raw = ("X-GitHub-Reason: mention\r\nSubject: " + id + "\r\n\r\n" + body + "\r\n").getBytes( StandardCharsets.ISO_8859_1 );
            e.raw[ e.raw.length - 3 ] = (byte)0xE9;
            emails.put( id, e );
            return e;
        }

        void stop() {
            http.stop( 0 );
        }

        MockServer standardFixture() {
            mailbox( "mb-inbox", "Inbox", "inbox", null );
            mailbox( "mb-trash", "Trash", "trash", null );
            mailbox( "mb-bug", "bugmail", null, null );
            mailbox( "mb-work", "work", null, null );
            mailbox( "mb-sub", "bugmail", null, "mb-work" );
            mailbox( "mb-play", "play", null, null );
            mailbox( "mb-dup1", "dup", null, "mb-work" );
            mailbox( "mb-dup2", "dup", null, "mb-play" );
            // Deliberately added out of date order; five in the bugmail label, two of them shared
            // with the inbox.
            email( "Ee", "2026-08-11T21:07:39Z", "five", "mb-bug" );
            email( "Ea", "2026-08-09T10:00:00Z", "one", "mb-bug", "mb-inbox" );
            email( "Ec", "2026-08-10T10:00:00Z", "three", "mb-bug" );
            email( "Eb", "2026-08-09T11:00:00Z", "two", "mb-bug" );
            email( "Ed", "2026-08-10T12:30:00Z", "four", "mb-bug", "mb-inbox" );
            email( "Ex", "2026-08-12T00:00:00Z", "unrelated", "mb-inbox" );
            return this;
        }
    }

    static JmapDownloader.Options options( MockServer server, Path dir ) {
        JmapDownloader.Options o = new JmapDownloader.Options();
        o.sessionUrl = server.base + "/session";
        o.token = TOKEN;
        o.outputDir = dir;
        o.mailbox = "bugmail";
        return o;
    }

    static List<String> run( JmapDownloader.Options o, int expectedExit, String message ) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = new JmapDownloader( o, new PrintStream( out, true ), new PrintStream( err, true ) ).run();
        checkEquals( Integer.valueOf( expectedExit ), Integer.valueOf( exit ), message + ": exit code; stderr was: " + err );
        List<String> lines = new ArrayList<String>();
        for (String line : out.toString().split( "\n" )) {
            if (! line.isEmpty()) {
                lines.add( line );
            }
        }
        return lines;
    }

    static List<String> names( List<String> paths ) {
        List<String> names = new ArrayList<String>();
        for (String p : paths) {
            names.add( Paths.get( p ).getFileName().toString() );
        }
        return names;
    }

    static List<String> listDir( Path dir ) throws IOException {
        List<String> names = new ArrayList<String>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream( dir )) {
            for (Path p : ds) {
                names.add( p.getFileName().toString() );
            }
        }
        Collections.sort( names );
        return names;
    }

    static void testDownloadAndIncremental() throws Exception {
        MockServer server = new MockServer().standardFixture();
        Path dir = Files.createTempDirectory( "jmaptest" );
        try {
            // Two nested mailboxes are both called "dup", so the bare name is ambiguous
            JmapDownloader.Options ambiguous = options( server, dir );
            ambiguous.mailbox = "dup";
            try {
                run( ambiguous, 0, "ambiguous" );
                check( false, "an ambiguous mailbox name should be rejected" );
            } catch (IOException e) {
                check( e.getMessage().contains( "ambiguous" ) && e.getMessage().contains( "work/dup" ) && e.getMessage().contains( "play/dup" ), "ambiguity message names the candidates: " + e.getMessage() );
            }

            // A top-level mailbox wins over a nested one of the same name (and matching ignores case)
            JmapDownloader.Options o = options( server, dir );
            o.mailbox = "BUGMAIL";
            List<String> first = run( o, 0, "first run" );
            checkEquals( Arrays.asList( "20260809T100000Z-Ea.msg", "20260809T110000Z-Eb.msg", "20260810T100000Z-Ec.msg",
                                        "20260810T123000Z-Ed.msg", "20260811T210739Z-Ee.msg" ), names( first ), "files reported oldest first despite paging at 2 per call" );
            checkEquals( 5, listDir( dir ).size() - 1, "five message files (plus state file) on disk: " + listDir( dir ) );
            byte[] expected = server.emails.get( "Ea" ).raw;
            check( Arrays.equals( expected, Files.readAllBytes( dir.resolve( "20260809T100000Z-Ea.msg" ) ) ), "message bytes are written untouched" );
            check( Files.exists( dir.resolve( JmapDownloader.STATE_FILE ) ), "state file exists" );
            check( server.unauthorized == 0, "the token was always sent" );

            // Second run has nothing to do, and doesn't even fetch emails
            int getsBefore = Collections.frequency( server.methodsCalled, "Email/get" );
            List<String> second = run( o, 0, "second run" );
            check( second.isEmpty(), "nothing new on second run: " + second );
            checkEquals( Integer.valueOf( getsBefore ), Integer.valueOf( Collections.frequency( server.methodsCalled, "Email/get" ) ), "no Email/get when there is nothing new" );

            // New mail arrives, and the user has meanwhile moved the old files away
            for (Path p : Files.newDirectoryStream( dir, "*.msg" )) {
                Files.delete( p );
            }
            server.email( "Ef", "2026-08-13T08:00:00Z", "six", "mb-bug" );
            List<String> third = run( o, 0, "third run" );
            checkEquals( Arrays.asList( "20260813T080000Z-Ef.msg" ), names( third ), "only the new message is downloaded" );

            // Deleting the state file makes everything download again
            Files.delete( dir.resolve( JmapDownloader.STATE_FILE ) );
            checkEquals( 6, run( o, 0, "after state reset" ).size(), "everything is downloaded again without state" );
            check( server.setRequests.isEmpty(), "nothing is modified on the server by default" );
        } finally {
            server.stop();
        }
    }

    static void testLimitAndResume() throws Exception {
        MockServer server = new MockServer().standardFixture();
        Path dir = Files.createTempDirectory( "jmaptest" );
        try {
            JmapDownloader.Options o = options( server, dir );
            o.limit = 2;
            checkEquals( Arrays.asList( "20260809T100000Z-Ea.msg", "20260809T110000Z-Eb.msg" ), names( run( o, 0, "limited run" ) ), "limit takes the oldest" );
            checkEquals( Arrays.asList( "20260810T100000Z-Ec.msg", "20260810T123000Z-Ed.msg" ), names( run( o, 0, "limited run 2" ) ), "next run resumes after them" );
            o.limit = -1;
            checkEquals( Arrays.asList( "20260811T210739Z-Ee.msg" ), names( run( o, 0, "final run" ) ), "final run gets the rest" );
        } finally {
            server.stop();
        }
    }

    static void testPathAndRoleSelection() throws Exception {
        MockServer server = new MockServer().standardFixture();
        server.email( "Es", "2026-08-14T00:00:00Z", "sub", "mb-sub" );
        Path dir = Files.createTempDirectory( "jmaptest" );
        try {
            JmapDownloader.Options o = options( server, dir );
            o.mailbox = "work/bugmail";
            checkEquals( Arrays.asList( "20260814T000000Z-Es.msg" ), names( run( o, 0, "path" ) ), "Parent/Child path selects the nested mailbox" );

            Path dir2 = Files.createTempDirectory( "jmaptest" );
            o = options( server, dir2 );
            o.mailbox = null;
            o.role = "inbox";
            checkEquals( Arrays.asList( "20260809T100000Z-Ea.msg", "20260810T123000Z-Ed.msg", "20260812T000000Z-Ex.msg" ), names( run( o, 0, "role" ) ), "role selects the inbox" );

            o.mailbox = "nonexistent";
            try {
                run( o, 0, "missing" );
                check( false, "a missing mailbox should be an error" );
            } catch (IOException e) {
                check( e.getMessage().contains( "nonexistent" ), "error names the mailbox: " + e.getMessage() );
            }
        } finally {
            server.stop();
        }
    }

    static void testListMailboxes() throws Exception {
        MockServer server = new MockServer().standardFixture();
        Path dir = Files.createTempDirectory( "jmaptest" );
        try {
            JmapDownloader.Options o = options( server, dir );
            o.listMailboxes = true;
            List<String> lines = run( o, 0, "list" );
            checkEquals( Arrays.asList( "Inbox  [inbox]", "Trash  [trash]", "bugmail", "work", "work/bugmail", "play", "work/dup", "play/dup" ), lines, "mailbox listing" );
            checkEquals( 0, listDir( dir ).size(), "listing writes nothing" );
        } finally {
            server.stop();
        }
    }

    static void testFailedDownloadIsRetried() throws Exception {
        MockServer server = new MockServer().standardFixture();
        Path dir = Files.createTempDirectory( "jmaptest" );
        try {
            JmapDownloader.Options o = options( server, dir );
            o.mailbox = "bugmail";
            server.failDownloads.add( "Ec" );
            List<String> first = run( o, 1, "run with a failure" );
            checkEquals( 4, first.size(), "the other messages are still downloaded" );
            check( ! Files.exists( dir.resolve( "20260810T100000Z-Ec.msg" ) ), "no file for the failed message" );
            check( ! Files.exists( dir.resolve( ".20260810T100000Z-Ec.msg.part" ) ), "no leftover partial file" );
            server.failDownloads.clear();
            checkEquals( Arrays.asList( "20260810T100000Z-Ec.msg" ), names( run( o, 0, "retry" ) ), "failed message is retried next time" );
        } finally {
            server.stop();
        }
    }

    static void testUnlabelAndTrash() throws Exception {
        MockServer server = new MockServer().standardFixture();
        Path dir = Files.createTempDirectory( "jmaptest" );
        try {
            JmapDownloader.Options o = options( server, dir );
            o.unlabel = true;
            run( o, 0, "unlabel" );
            checkEquals( new LinkedHashSet<String>( Arrays.asList( "mb-inbox" ) ), server.emails.get( "Ea" ).mailboxIds, "label removed, inbox kept" );
            checkEquals( new LinkedHashSet<String>( Arrays.asList( "mb-bug" ) ), server.emails.get( "Eb" ).mailboxIds, "sole mailbox is never removed" );
            checkEquals( new LinkedHashSet<String>( Arrays.asList( "mb-inbox" ) ), server.emails.get( "Ex" ).mailboxIds, "unrelated mail untouched" );
        } finally {
            server.stop();
        }

        server = new MockServer().standardFixture();
        dir = Files.createTempDirectory( "jmaptest" );
        try {
            JmapDownloader.Options o = options( server, dir );
            o.trash = true;
            run( o, 0, "trash" );
            for (String id : Arrays.asList( "Ea", "Eb", "Ec", "Ed", "Ee" )) {
                checkEquals( new LinkedHashSet<String>( Arrays.asList( "mb-trash" ) ), server.emails.get( id ).mailboxIds, id + " moved to trash" );
            }
            checkEquals( new LinkedHashSet<String>( Arrays.asList( "mb-inbox" ) ), server.emails.get( "Ex" ).mailboxIds, "unrelated mail untouched" );
            check( run( o, 0, "after trash" ).isEmpty(), "nothing further to do" );
        } finally {
            server.stop();
        }

        // If a download fails, that message must not be touched on the server
        server = new MockServer().standardFixture();
        dir = Files.createTempDirectory( "jmaptest" );
        try {
            JmapDownloader.Options o = options( server, dir );
            o.trash = true;
            server.failDownloads.add( "Eb" );
            run( o, 1, "trash with failure" );
            checkEquals( new LinkedHashSet<String>( Arrays.asList( "mb-bug" ) ), server.emails.get( "Eb" ).mailboxIds, "failed message stays put" );
        } finally {
            server.stop();
        }
    }

    static void testBadToken() throws Exception {
        MockServer server = new MockServer().standardFixture();
        Path dir = Files.createTempDirectory( "jmaptest" );
        try {
            JmapDownloader.Options o = options( server, dir );
            o.token = "wrong";
            try {
                run( o, 0, "bad token" );
                check( false, "a bad token should fail" );
            } catch (IOException e) {
                check( e.getMessage().contains( "401" ) && e.getMessage().contains( "token" ), "message mentions the token: " + e.getMessage() );
                check( ! e.getMessage().contains( "wrong" ), "token is not echoed" );
            }
        } finally {
            server.stop();
        }
    }

    static void testSecurityChecks() throws Exception {
        try {
            JmapClient.requireSecure( URI.create( "http://api.example.com/jmap/session" ) );
            check( false, "cleartext http to a remote host must be refused" );
        } catch (IOException expected) {
        }
        JmapClient.requireSecure( URI.create( "https://api.fastmail.com/jmap/session" ) );
        JmapClient.requireSecure( URI.create( "http://127.0.0.1:8080/session" ) );

        // A redirect to a different host must not carry the token
        final String[] seenAuth = new String[ 1 ];
        HttpServer other = HttpServer.create( new InetSocketAddress( InetAddress.getLoopbackAddress(), 0 ), 0 );
        other.createContext( "/", ex -> {
            seenAuth[ 0 ] = String.valueOf( ex.getRequestHeaders().getFirst( "Authorization" ) );
            ex.sendResponseHeaders( 200, -1 );
            ex.close();
        } );
        other.start();
        MockServer server = new MockServer();
        try {
            server.http.createContext( "/redirect", ex -> {
                // "localhost" is a different host name from the 127.0.0.1 the client was pointed at
                ex.getResponseHeaders().set( "Location", "http://localhost:" + other.getAddress().getPort() + "/x" );
                ex.sendResponseHeaders( 302, -1 );
                ex.close();
            } );
            server.mailbox( "mb-bug", "bugmail", null, null );
            JmapClient client = new JmapClient( server.base + "/session", TOKEN, null );
            client.connect();
            // downloadUrl is only used via downloadBlob; point a client at the redirecting URL directly
            JmapClient redirecting = new JmapClient( server.base + "/redirect", TOKEN, null );
            try {
                redirecting.connect();
            } catch (IOException expectedBecauseEmptyBody) {
            }
            checkEquals( "null", seenAuth[ 0 ], "Authorization header is not forwarded to another host" );
        } finally {
            other.stop( 0 );
            server.stop();
        }
    }

    static void testFilenames() {
        JmapClient.Email e = new JmapClient.Email( "a/b c", "2026-01-02T03:04:05Z", "blob", new HashSet<String>() );
        checkEquals( "20260102T030405Z-a_b_c.msg", JmapDownloader.filenameFor( e ), "filename is sanitized" );
        e = new JmapClient.Email( "x", null, "blob", new HashSet<String>() );
        checkEquals( "unknown-x.msg", JmapDownloader.filenameFor( e ), "missing date" );
    }

    static void testToken() throws Exception {
        Map<String, String> env = new HashMap<String, String>();
        JmapDownloader.Options o = new JmapDownloader.Options();
        try {
            JmapDownloader.readToken( o, null, env );
            check( false, "missing token should be an error" );
        } catch (IOException expected) {
        }
        env.put( "FASTMAIL_API_TOKEN", " fm \n" );
        checkEquals( "fm", JmapDownloader.readToken( o, null, env ), "FASTMAIL_API_TOKEN fallback" );
        env.put( "JMAP_TOKEN", "jm" );
        checkEquals( "jm", JmapDownloader.readToken( o, null, env ), "JMAP_TOKEN wins" );
        Path f = Files.createTempFile( "tok", "" );
        Files.write( f, "from-file\n".getBytes() );
        checkEquals( "from-file", JmapDownloader.readToken( o, f, env ), "token file wins over env" );
        Files.delete( f );
    }

    public static void main( String[] args ) throws Exception {
        testFilenames();
        testToken();
        testListMailboxes();
        testDownloadAndIncremental();
        testLimitAndResume();
        testPathAndRoleSelection();
        testFailedDownloadIsRetried();
        testUnlabelAndTrash();
        testBadToken();
        testSecurityChecks();
        if (_failures > 0) {
            System.err.println( _failures + " check(s) failed" );
            System.exit( 1 );
        }
        System.out.println( "JmapTest: all checks passed" );
    }
}
