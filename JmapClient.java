/*
 * JmapClient.java
 * (c) staktrace systems, 2026.
 * This code is BSD-licensed.
 *
 * A small JMAP (RFC 8620 / RFC 8621) client; just enough to find a mailbox, list the
 * emails in it, download them as raw RFC 5322 messages, and optionally move them.
 */

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

public class JmapClient {
    public static final String CORE = "urn:ietf:params:jmap:core";
    public static final String MAIL = "urn:ietf:params:jmap:mail";

    private static final int MAX_REDIRECTS = 5;

    public static class Mailbox {
        public final String id;
        public final String name;
        public final String role;
        public final String parentId;
        public String path;

        Mailbox( String id, String name, String role, String parentId ) {
            this.id = id;
            this.name = name;
            this.role = role;
            this.parentId = parentId;
            this.path = name;
        }
    }

    public static class Email {
        public final String id;
        public final String receivedAt;
        public final String blobId;
        public final Set<String> mailboxIds;

        Email( String id, String receivedAt, String blobId, Set<String> mailboxIds ) {
            this.id = id;
            this.receivedAt = receivedAt;
            this.blobId = blobId;
            this.mailboxIds = mailboxIds;
        }
    }

    private final HttpClient _http;
    private final String _sessionUrl;
    private final String _token;
    private String _apiUrl;
    private String _downloadUrl;
    private String _accountId;

    // accountId may be null, in which case the session's primary mail account is used.
    public JmapClient( String sessionUrl, String token, String accountId ) {
        _sessionUrl = sessionUrl;
        _token = token;
        _accountId = accountId;
        // Redirects are followed by hand so that the token is never sent to a different host.
        _http = HttpClient.newBuilder()
                .followRedirects( HttpClient.Redirect.NEVER )
                .connectTimeout( Duration.ofSeconds( 30 ) )
                .build();
    }

    public String getAccountId() {
        return _accountId;
    }

    // Never send the bearer token in cleartext, except to the local machine (used by the tests).
    static void requireSecure( URI uri ) throws IOException {
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if ("https".equalsIgnoreCase( scheme )) {
            return;
        }
        if ("http".equalsIgnoreCase( scheme ) && host != null
                && (host.equals( "localhost" ) || host.equals( "127.0.0.1" ) || host.equals( "[::1]" ))) {
            return;
        }
        throw new IOException( "Refusing to send credentials to non-HTTPS URL: " + uri );
    }

    private HttpResponse<InputStream> send( String method, String url, String body ) throws IOException {
        URI uri = URI.create( url );
        String originalHost = uri.getHost();
        for (int redirects = 0; ; redirects++) {
            requireSecure( uri );
            HttpRequest.Builder builder = HttpRequest.newBuilder( uri ).timeout( Duration.ofMinutes( 5 ) );
            // Only authenticate to the host we were originally pointed at.
            if (uri.getHost() != null && uri.getHost().equalsIgnoreCase( originalHost )) {
                builder.header( "Authorization", "Bearer " + _token );
            }
            if (body != null) {
                builder.header( "Content-Type", "application/json" );
                builder.method( method, HttpRequest.BodyPublishers.ofString( body ) );
            } else {
                builder.method( method, HttpRequest.BodyPublishers.noBody() );
            }
            HttpResponse<InputStream> response;
            try {
                response = _http.send( builder.build(), HttpResponse.BodyHandlers.ofInputStream() );
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException( "Interrupted", ie );
            }
            int status = response.statusCode();
            if (status >= 300 && status < 400 && response.headers().firstValue( "Location" ).isPresent()) {
                response.body().close();
                if (redirects >= MAX_REDIRECTS) {
                    throw new IOException( "Too many redirects from " + url );
                }
                uri = uri.resolve( response.headers().firstValue( "Location" ).get() );
                continue;
            }
            if (status < 200 || status >= 300) {
                String text;
                try (InputStream in = response.body()) {
                    text = new String( in.readNBytes( 500 ), StandardCharsets.UTF_8 );
                }
                String hint = (status == 401 || status == 403) ? " (is the API token valid, and does it have Mail access?)" : "";
                throw new IOException( "HTTP " + status + " from " + uri.getHost() + hint + ": " + text );
            }
            return response;
        }
    }

    private String sendForString( String method, String url, String body ) throws IOException {
        HttpResponse<InputStream> response = send( method, url, body );
        try (InputStream in = response.body()) {
            return new String( in.readAllBytes(), StandardCharsets.UTF_8 );
        }
    }

    // Fetches the session resource, which tells us the API and download URLs and the account to use.
    public void connect() throws IOException {
        Map<String, Object> session = Json.object( Json.parse( sendForString( "GET", _sessionUrl, null ) ) );
        _apiUrl = Json.string( session.get( "apiUrl" ) );
        _downloadUrl = Json.string( session.get( "downloadUrl" ) );
        if (_accountId == null) {
            Object primary = Json.object( session.get( "primaryAccounts" ) ).get( MAIL );
            if (primary == null) {
                throw new IOException( "Session has no primary mail account; use --account to pick one" );
            }
            _accountId = Json.string( primary );
        }
        Object accounts = session.get( "accounts" );
        if (accounts != null && ! Json.object( accounts ).containsKey( _accountId )) {
            throw new IOException( "Account " + _accountId + " not found in session" );
        }
    }

    // Calls a single JMAP method (accountId is filled in) and returns its response arguments.
    public Map<String, Object> call( String method, Map<String, Object> args ) throws IOException {
        if (_apiUrl == null) {
            throw new IllegalStateException( "connect() has not been called" );
        }
        Map<String, Object> fullArgs = new LinkedHashMap<String, Object>();
        fullArgs.put( "accountId", _accountId );
        fullArgs.putAll( args );
        List<Object> invocation = Arrays.asList( method, fullArgs, "c0" );
        Map<String, Object> request = new LinkedHashMap<String, Object>();
        request.put( "using", Arrays.asList( CORE, MAIL ) );
        request.put( "methodCalls", Arrays.asList( (Object)invocation ) );

        Map<String, Object> response = Json.object( Json.parse( sendForString( "POST", _apiUrl, Json.write( request ) ) ) );
        List<Object> responses = Json.array( response.get( "methodResponses" ) );
        if (responses.isEmpty()) {
            throw new IOException( "Empty response to " + method );
        }
        List<Object> first = Json.array( responses.get( 0 ) );
        String name = Json.string( first.get( 0 ) );
        Map<String, Object> result = Json.object( first.get( 1 ) );
        if (name.equals( "error" )) {
            throw new IOException( method + " failed: " + result.get( "type" )
                    + (result.get( "description" ) != null ? " (" + result.get( "description" ) + ")" : "") );
        }
        if (! name.equals( method )) {
            throw new IOException( "Unexpected response " + name + " to " + method );
        }
        return result;
    }

    public List<Mailbox> getMailboxes() throws IOException {
        Map<String, Object> args = new LinkedHashMap<String, Object>();
        args.put( "ids", null );
        args.put( "properties", Arrays.asList( "id", "name", "role", "parentId" ) );
        List<Object> list = Json.array( call( "Mailbox/get", args ).get( "list" ) );

        Map<String, Mailbox> byId = new LinkedHashMap<String, Mailbox>();
        for (Object item : list) {
            Map<String, Object> m = Json.object( item );
            String id = Json.string( m.get( "id" ) );
            byId.put( id, new Mailbox( id, Json.string( m.get( "name" ) ),
                    (String)m.get( "role" ), (String)m.get( "parentId" ) ) );
        }
        // Build "Parent/Child" paths
        for (Mailbox mailbox : byId.values()) {
            StringBuilder path = new StringBuilder( mailbox.name );
            Set<String> seen = new HashSet<String>();
            for (Mailbox p = byId.get( mailbox.parentId ); p != null && seen.add( p.id ); p = byId.get( p.parentId )) {
                path.insert( 0, p.name + "/" );
            }
            mailbox.path = path.toString();
        }
        return new ArrayList<Mailbox>( byId.values() );
    }

    // Finds a mailbox (label/folder) by full path ("Parent/Child") or, if that is unambiguous,
    // by bare name. Matching is case-insensitive.
    public static Mailbox findMailbox( List<Mailbox> mailboxes, String nameOrPath ) throws IOException {
        List<Mailbox> matches = new ArrayList<Mailbox>();
        for (Mailbox m : mailboxes) {
            if (m.path.equalsIgnoreCase( nameOrPath )) {
                return m;
            }
        }
        for (Mailbox m : mailboxes) {
            if (m.name.equalsIgnoreCase( nameOrPath )) {
                matches.add( m );
            }
        }
        if (matches.size() == 1) {
            return matches.get( 0 );
        }
        if (matches.isEmpty()) {
            throw new IOException( "No mailbox named '" + nameOrPath + "' (use --list-mailboxes to see what exists)" );
        }
        StringBuilder sb = new StringBuilder( "Mailbox name '" + nameOrPath + "' is ambiguous; use the full path:" );
        for (Mailbox m : matches) {
            sb.append( " '" ).append( m.path ).append( "'" );
        }
        throw new IOException( sb.toString() );
    }

    public static Mailbox findMailboxByRole( List<Mailbox> mailboxes, String role ) throws IOException {
        for (Mailbox m : mailboxes) {
            if (role.equalsIgnoreCase( m.role )) {
                return m;
            }
        }
        throw new IOException( "No mailbox with role '" + role + "'" );
    }

    // Returns the ids of every email in the mailbox, oldest first. The server may return fewer
    // ids per call than requested, so keep paging until it runs dry.
    public List<String> queryEmailIds( String mailboxId ) throws IOException {
        List<String> ids = new ArrayList<String>();
        while (true) {
            Map<String, Object> filter = new LinkedHashMap<String, Object>();
            filter.put( "inMailbox", mailboxId );
            Map<String, Object> sort = new LinkedHashMap<String, Object>();
            sort.put( "property", "receivedAt" );
            sort.put( "isAscending", Boolean.TRUE );
            Map<String, Object> args = new LinkedHashMap<String, Object>();
            args.put( "filter", filter );
            args.put( "sort", Arrays.asList( (Object)sort ) );
            args.put( "position", Long.valueOf( ids.size() ) );
            args.put( "limit", Long.valueOf( 500 ) );
            List<Object> page = Json.array( call( "Email/query", args ).get( "ids" ) );
            if (page.isEmpty()) {
                return ids;
            }
            for (Object id : page) {
                ids.add( Json.string( id ) );
            }
        }
    }

    public List<Email> getEmails( List<String> ids ) throws IOException {
        Map<String, Object> args = new LinkedHashMap<String, Object>();
        args.put( "ids", ids );
        args.put( "properties", Arrays.asList( "id", "receivedAt", "blobId", "mailboxIds" ) );
        Map<String, Object> result = call( "Email/get", args );
        Map<String, Email> byId = new HashMap<String, Email>();
        for (Object item : Json.array( result.get( "list" ) )) {
            Map<String, Object> e = Json.object( item );
            Set<String> mailboxIds = new LinkedHashSet<String>( Json.object( e.get( "mailboxIds" ) ).keySet() );
            String id = Json.string( e.get( "id" ) );
            byId.put( id, new Email( id, (String)e.get( "receivedAt" ), Json.string( e.get( "blobId" ) ), mailboxIds ) );
        }
        // Preserve the requested order; skip anything that vanished in the meantime.
        List<Email> emails = new ArrayList<Email>();
        for (String id : ids) {
            Email email = byId.get( id );
            if (email != null) {
                emails.add( email );
            }
        }
        return emails;
    }

    // Downloads a blob (the raw RFC 5322 message, for an email's blobId) to the given file.
    public void downloadBlob( String blobId, String name, Path dest ) throws IOException {
        String url = _downloadUrl
                .replace( "{accountId}", encode( _accountId ) )
                .replace( "{blobId}", encode( blobId ) )
                .replace( "{name}", encode( name ) )
                .replace( "{type}", encode( "message/rfc822" ) );
        HttpResponse<InputStream> response = send( "GET", url, null );
        try (InputStream in = response.body()) {
            Files.copy( in, dest, StandardCopyOption.REPLACE_EXISTING );
        }
    }

    private static String encode( String s ) {
        return URLEncoder.encode( s, StandardCharsets.UTF_8 ).replace( "+", "%20" );
    }

    // Applies Email/set updates. Each patch is keyed by email id. Returns a map of
    // email id to error type for the ones the server refused.
    public Map<String, String> updateEmails( Map<String, Map<String, Object>> patches ) throws IOException {
        Map<String, String> failures = new LinkedHashMap<String, String>();
        if (patches.isEmpty()) {
            return failures;
        }
        Map<String, Object> args = new LinkedHashMap<String, Object>();
        args.put( "update", patches );
        Map<String, Object> result = call( "Email/set", args );
        Object notUpdated = result.get( "notUpdated" );
        if (notUpdated != null) {
            for (Map.Entry<String, Object> entry : Json.object( notUpdated ).entrySet() ) {
                Object type = Json.object( entry.getValue() ).get( "type" );
                failures.put( entry.getKey(), String.valueOf( type ) );
            }
        }
        return failures;
    }
}
