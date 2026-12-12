mailtools
=========
3 simple steps to download all of your Gmail:

1. Download the code:

  $ git clone https://github.com/staktrace/mailtools

2. Build the code:

  $ javac *.java

3. Download your mail:

  $ java GmailDownloader
  (enter username and password at the prompts)

This will download all of your mail and store it in RFC822-encoded files, starting at 00001.msg and counting up.
You can abort the download at any time by hitting ctrl+c, and resume it later from where you left off by running it with the -s option:

  $ java GmailDownloader -s &lt;index&gt;

where &lt;index&gt; is the last one that got downloaded.

For non-Gmail hosts that use regular IMAP, steps 1 and 2 are the same; but modify step 3 to specify the host and port:

  $ java ImapDownloader mail.dreamhost.com 993

Run "java GmailDownloader --help" or "java ImapDownloader --help" for more help on the commands you can use.

JMAP (Fastmail and others)
--------------------------
`JmapDownloader` does the same job as `ImapDownloader`, but over [JMAP](https://jmap.io/) (RFC 8620/8621), which is what Fastmail's API speaks. It needs Java 11 or later and has no other dependencies. It downloads all the messages in one mailbox (what Fastmail calls a label or folder) into a directory, one RFC822-encoded file per message.

1. Create an API token. In Fastmail go to Settings -> Privacy & Security -> Manage API tokens -> New API token, pick the JMAP type, and give it "Read-only access" (Mail only is plenty). That is all you need unless you want to use `--unlabel` or `--trash` below, which modify messages and need the "Email" scope instead. The token is shown only once, so copy it somewhere safe.

2. Give the token to the tool, either in an environment variable (`JMAP_TOKEN`, or `FASTMAIL_API_TOKEN`) or in a file that only you can read:

        $ export JMAP_TOKEN=fmu1-...
        $ echo 'fmu1-...' > ~/.jmap-token; chmod 600 ~/.jmap-token    # then use --token-file ~/.jmap-token

   The token is never accepted on the command line (where other users could see it in `ps`), and it is only ever sent over HTTPS to the host named in the JMAP session.

3. Build and run:

        $ javac *.java
        $ java JmapDownloader --list-mailboxes
        $ java JmapDownloader -m bugmail -o ~/bugmail-spool

Messages are written as `<output dir>/<received date>-<email id>.msg` (for example `20261201T153000Z-Sab12cd.msg`), so that sorting the file names gives you the order the mail arrived in. The files are byte-for-byte what the server has, so line endings are CRLF. Each downloaded path is printed on stdout, oldest first; progress and errors go to stderr.

It is incremental: the ids of the messages it has saved are appended to `.jmap-downloaded` in the output directory (change this with `--state`), and later runs skip those, even if you have since moved or deleted the `.msg` files. Delete that file to download everything again. Ctrl+C at any time is safe; the next run picks up where this one stopped, and a message whose download failed is retried on the next run.

Options:

* `-m <name>` selects the mailbox by name (case-insensitive), or by `Parent/Child` path for nested ones. If a bare name is ambiguous it tells you which paths to use instead. `-r <role>` picks by JMAP role (`inbox`, `archive`, `trash`, ...) instead; with neither option you get the Inbox.
* `-n <count>` downloads at most that many new messages (oldest first).
* `-u <url>` sets the JMAP session URL, for providers other than Fastmail (the default is `https://api.fastmail.com/jmap/session`). `--account <id>` picks an account other than the primary mail account.
* `--unlabel` and `--trash` are the analogs of the IMAP tools' delete option. They are off by default, so nothing on the server is changed unless you ask. After a successful download, `--unlabel` removes the mailbox from the messages that were just saved (messages that are in no other mailbox are left alone, since JMAP doesn't allow that), and `--trash` moves them to Trash. Only messages saved during that run are touched.

Run `java JmapDownloader --help` for the full list. The tests, which run against a small mock JMAP server and need no account, are run with `java JsonTest` and `java JmapTest`.

### Feeding Fastmail bugmail to bugmash

The [bugmash](https://github.com/staktrace/bugmash) scraper (`scraper/` in that repo) reads exactly one raw message on stdin, and writes the results to its database. It does not recognize messages it has seen before, so feeding it the same message twice makes duplicate rows. The downloader's incremental state is what prevents that, so don't delete `.jmap-downloaded`. To pull everything labelled `bugmail` into the database:

    $ cd ~/scraper                       # the scraper drops any message it can't parse (plus a .err file) in the current directory
    $ java -cp ~/mailtools JmapDownloader -m bugmail -o ~/bugmail-spool |
          while read -r f; do ./target/release/scraper < "$f" && rm "$f"; done

(`./target/release/scraper` is what `cargo build --release` produces in bugmash's `scraper/` directory, and the database connection is configured in `~/.bugmash/scraper.mysql.cnf` as described there.) If your bugmail is PGP-encrypted, replace the scraper command in the loop with `./decrypt_mail.awk < "$f" | ./target/release/scraper` (the awk script is in the same directory). Run the whole pipeline from cron to keep the database up to date.
