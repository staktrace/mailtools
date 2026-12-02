/*
 * JmapDownloader.java
 * (c) staktrace systems, 2026.
 * This code is BSD-licensed.
 *
 * Downloads the emails in a JMAP mailbox (a "label", for Fastmail) as RFC822-encoded
 * .msg files, much like ImapDownloader does over IMAP.
 */

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class JmapDownloader {
    public static final String DEFAULT_SESSION_URL = "https://api.fastmail.com/jmap/session";
    public static final String STATE_FILE = ".jmap-downloaded";
    private static final int BATCH = 50;

    public static class Options {
        public String sessionUrl = DEFAULT_SESSION_URL;
        public String token;
        public String accountId;
        public String mailbox;      // name or path, takes precedence over role
        public String role = "inbox";
        public Path outputDir = Paths.get( "." );
        public Path stateFile;      // defaults to STATE_FILE in the output dir
        public int limit = -1;
        public boolean unlabel;
        public boolean trash;
        public boolean listMailboxes;
    }

    private final Options _options;
    private final JmapClient _client;
    private final PrintStream _out;
    private final PrintStream _err;

    public JmapDownloader( Options options, PrintStream out, PrintStream err ) {
        _options = options;
        _client = new JmapClient( options.sessionUrl, options.token, options.accountId );
        _out = out;
        _err = err;
    }

    // Turns "2026-08-11T21:07:39Z" and an email id into "20260811T210739Z-<id>.msg". The date prefix
    // makes a directory listing come out in the order that the mail arrived.
    static String filenameFor( JmapClient.Email email ) {
        String stamp = "unknown";
        if (email.receivedAt != null && email.receivedAt.matches( "\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d.*" )) {
            stamp = email.receivedAt.substring( 0, 19 ).replace( "-", "" ).replace( ":", "" ) + "Z";
        }
        return stamp + "-" + email.id.replaceAll( "[^A-Za-z0-9_.-]", "_" ) + ".msg";
    }

    private Set<String> loadState( Path stateFile ) throws IOException {
        Set<String> done = new HashSet<String>();
        if (Files.exists( stateFile )) {
            for (String line : Files.readAllLines( stateFile, StandardCharsets.UTF_8 )) {
                if (! line.isBlank()) {
                    done.add( line.trim() );
                }
            }
        }
        return done;
    }

    // Returns the process exit code. Paths of newly downloaded files go to the "out" stream, one per
    // line, oldest first; progress and errors go to "err".
    public int run() throws IOException {
        _client.connect();
        List<JmapClient.Mailbox> mailboxes = _client.getMailboxes();
        if (_options.listMailboxes) {
            for (JmapClient.Mailbox m : mailboxes) {
                _out.println( m.path + (m.role != null ? "  [" + m.role + "]" : "") );
            }
            return 0;
        }

        JmapClient.Mailbox mailbox = (_options.mailbox != null)
                ? JmapClient.findMailbox( mailboxes, _options.mailbox )
                : JmapClient.findMailboxByRole( mailboxes, _options.role );
        JmapClient.Mailbox trash = _options.trash ? JmapClient.findMailboxByRole( mailboxes, "trash" ) : null;

        Files.createDirectories( _options.outputDir );
        Path stateFile = (_options.stateFile != null) ? _options.stateFile : _options.outputDir.resolve( STATE_FILE );
        Set<String> done = loadState( stateFile );

        List<String> ids = _client.queryEmailIds( mailbox.id );
        _err.println( "Found " + ids.size() + " messages in '" + mailbox.path + "'." );
        List<String> todo = new ArrayList<String>();
        for (String id : ids) {
            if (! done.contains( id )) {
                todo.add( id );
            }
        }
        if (_options.limit >= 0 && todo.size() > _options.limit) {
            todo = todo.subList( 0, _options.limit );
        }
        _err.println( todo.size() + " not downloaded yet." );

        int failures = 0;
        List<JmapClient.Email> downloaded = new ArrayList<JmapClient.Email>();
        for (int start = 0; start < todo.size(); start += BATCH) {
            List<String> batch = todo.subList( start, Math.min( start + BATCH, todo.size() ) );
            for (JmapClient.Email email : _client.getEmails( batch )) {
                Path dest = _options.outputDir.resolve( filenameFor( email ) );
                Path partial = _options.outputDir.resolve( "." + dest.getFileName() + ".part" );
                try {
                    _client.downloadBlob( email.blobId, email.id + ".eml", partial );
                    Files.move( partial, dest, StandardCopyOption.REPLACE_EXISTING );
                } catch (IOException e) {
                    Files.deleteIfExists( partial );
                    _err.println( "Error downloading message " + email.id + ": " + e.getMessage() );
                    failures++;
                    continue;
                }
                // Record progress as we go so that an aborted run can resume where it left off.
                Files.write( stateFile, (email.id + "\n").getBytes( StandardCharsets.UTF_8 ),
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND );
                downloaded.add( email );
                _err.println( "Downloaded " + email.id + " -> " + dest.getFileName() );
                _out.println( dest );
                _out.flush();
            }
        }

        if (_options.unlabel || _options.trash) {
            failures += postProcess( downloaded, mailbox, trash );
        }
        return (failures == 0) ? 0 : 1;
    }

    // Does the optional server-side cleanup, only ever for messages that were successfully saved
    // to disk during this run. Returns the number of messages that could not be updated.
    private int postProcess( List<JmapClient.Email> downloaded, JmapClient.Mailbox mailbox, JmapClient.Mailbox trash ) throws IOException {
        int failures = 0;
        for (int start = 0; start < downloaded.size(); start += BATCH) {
            Map<String, Map<String, Object>> patches = new LinkedHashMap<String, Map<String, Object>>();
            for (JmapClient.Email email : downloaded.subList( start, Math.min( start + BATCH, downloaded.size() ) )) {
                Map<String, Object> patch = new LinkedHashMap<String, Object>();
                if (trash != null) {
                    // Like GmailDownloader's delete, this moves to the trash rather than destroying anything.
                    Map<String, Object> only = new LinkedHashMap<String, Object>();
                    only.put( trash.id, Boolean.TRUE );
                    patch.put( "mailboxIds", only );
                } else if (email.mailboxIds.size() > 1) {
                    patch.put( "mailboxIds/" + mailbox.id.replace( "~", "~0" ).replace( "/", "~1" ), null );
                } else {
                    // JMAP doesn't allow an email to be in no mailboxes at all.
                    _err.println( "Not removing '" + mailbox.path + "' from " + email.id + " because it is the only mailbox it is in." );
                    continue;
                }
                patches.put( email.id, patch );
            }
            Map<String, String> failed = _client.updateEmails( patches );
            for (Map.Entry<String, String> entry : failed.entrySet()) {
                _err.println( "Server refused to update " + entry.getKey() + ": " + entry.getValue() );
                failures++;
            }
            _err.println( "Updated " + (patches.size() - failed.size()) + " messages on the server." );
        }
        return failures;
    }

    static String readToken( Options options, Path tokenFile, Map<String, String> env ) throws IOException {
        String token = null;
        if (tokenFile != null) {
            token = new String( Files.readAllBytes( tokenFile ), StandardCharsets.UTF_8 ).trim();
        } else if (env.get( "JMAP_TOKEN" ) != null) {
            token = env.get( "JMAP_TOKEN" ).trim();
        } else if (env.get( "FASTMAIL_API_TOKEN" ) != null) {
            token = env.get( "FASTMAIL_API_TOKEN" ).trim();
        }
        if (token == null || token.isEmpty()) {
            throw new IOException( "No API token found. Set JMAP_TOKEN (or FASTMAIL_API_TOKEN) or use --token-file." );
        }
        return token;
    }

    public static void usage( PrintStream out ) {
        out.println( "Usage: java JmapDownloader [-m <mailbox> | -r <role>] [-o <dir>] [-n <count>] [options]" );
        out.println( "           Connects to a JMAP server (Fastmail by default), and downloads every message in the" );
        out.println( "           given mailbox (a label or folder) as an RFC822-encoded .msg file in the output directory." );
        out.println( "           Messages already downloaded by a previous run are skipped. The path of each newly" );
        out.println( "           downloaded file is printed to stdout, oldest message first; progress goes to stderr." );
        out.println();
        out.println( "       -m, --mailbox <name>    Mailbox name (e.g. bugmail), or Parent/Child path. Default is the Inbox." );
        out.println( "       -r, --role <role>       Select the mailbox by JMAP role instead (inbox, archive, trash, ...)." );
        out.println( "       -o, --output <dir>      Directory to write files to (created if needed). Default: current directory." );
        out.println( "       -n, --limit <count>     Download at most this many new messages (oldest first)." );
        out.println( "       -u, --session-url <url> JMAP session URL. Default: " + DEFAULT_SESSION_URL );
        out.println( "       --account <id>          Account id to use. Default: the primary mail account." );
        out.println( "       --token-file <file>     Read the API token from this file. Default: the JMAP_TOKEN (or" );
        out.println( "                               FASTMAIL_API_TOKEN) environment variable." );
        out.println( "       --state <file>          Where to remember downloaded message ids. Default: " + STATE_FILE + " in the" );
        out.println( "                               output directory." );
        out.println( "       --list-mailboxes        Print the mailboxes in the account and exit." );
        out.println( "       --unlabel               After downloading, remove the mailbox from the downloaded messages on the" );
        out.println( "                               server (needs a token with write access; skipped for messages that are in" );
        out.println( "                               no other mailbox)." );
        out.println( "       --trash                 After downloading, MOVE the downloaded messages to the Trash on the server" );
        out.println( "                               (needs a token with write access)." );
        out.println();
    }

    public static void main( String[] args ) throws IOException {
        Options options = new Options();
        Path tokenFile = null;
        try {
            for (int argIx = 0; argIx < args.length; argIx++) {
                String arg = args[ argIx ];
                if (arg.equals( "-m" ) || arg.equals( "--mailbox" )) {
                    options.mailbox = args[ ++argIx ];
                } else if (arg.equals( "-r" ) || arg.equals( "--role" )) {
                    options.role = args[ ++argIx ];
                } else if (arg.equals( "-o" ) || arg.equals( "--output" )) {
                    options.outputDir = Paths.get( args[ ++argIx ] );
                } else if (arg.equals( "-n" ) || arg.equals( "--limit" )) {
                    options.limit = Integer.parseInt( args[ ++argIx ] );
                } else if (arg.equals( "-u" ) || arg.equals( "--session-url" )) {
                    options.sessionUrl = args[ ++argIx ];
                } else if (arg.equals( "--account" )) {
                    options.accountId = args[ ++argIx ];
                } else if (arg.equals( "--token-file" )) {
                    tokenFile = Paths.get( args[ ++argIx ] );
                } else if (arg.equals( "--state" )) {
                    options.stateFile = Paths.get( args[ ++argIx ] );
                } else if (arg.equals( "--list-mailboxes" )) {
                    options.listMailboxes = true;
                } else if (arg.equals( "--unlabel" )) {
                    options.unlabel = true;
                } else if (arg.equals( "--trash" )) {
                    options.trash = true;
                } else if (arg.equals( "-h" ) || arg.equals( "--help" )) {
                    usage( System.out );
                    return;
                } else {
                    throw new IllegalArgumentException( "Unknown argument: " + arg );
                }
            }
            if (options.unlabel && options.trash) {
                throw new IllegalArgumentException( "--unlabel and --trash are mutually exclusive" );
            }
        } catch (Exception e) {
            if (e instanceof IllegalArgumentException && e.getMessage() != null) {
                System.err.println( e.getMessage() );
            }
            usage( System.err );
            System.exit( 2 );
            return;
        }

        int exitCode;
        try {
            options.token = readToken( options, tokenFile, System.getenv() );
            exitCode = new JmapDownloader( options, System.out, System.err ).run();
        } catch (IOException e) {
            System.err.println( "Error: " + e.getMessage() );
            exitCode = 1;
        }
        System.exit( exitCode );
    }
}
