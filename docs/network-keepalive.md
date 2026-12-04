# Remote connection keep-alives

InfiniFolder 0.1.18 pins Store's shared keep-alive implementation. Its backend
connections serve Folder and other suite applications through InfiniSelect.
Clients must not add protocol clients or their own heartbeat jobs. Install this
Folder update for remote behavior to change; updating Play alone does not replace
the installed provider.

The default period is 30 seconds: SSH server-alive for SFTP; NOOPs for idle pooled
FTP/FTPS commands; read-only filesystem queries for active SMB shares; OPTIONS
and negotiated HTTP/2 PINGs for WebDAV. SFTP also explicitly limits unanswered
heartbeats to three and enables TCP keep-alive. Source files are never modified.

Heartbeats are owned by the provider/pool, stop on close/disconnect, and do not
add an Android background service or wake lock. Failed/unsupported metadata
heartbeats stop until a later real request registers them again. Android suspend,
server policy and network failures can still interrupt sessions. Existing bounded
SFTP read reconnect/resume remains in Store; write operations are not replayed.

FTP stream-owned transfers retain a separate control connection and have no
competing NOOP reader, which could consume completion replies. They have TCP
keep-alive, but periodic protocol NOOP during retrieveFileStream/storeFileStream
is not claimed. SMB resource construction remains lazy; successful share access
starts its signal. WebDAV connection tests do not leave permanent OPTIONS jobs.
See [the library policy and tests](../libraries/libinfinistore/docs/connection-keepalive.md)
for exact limits and independently runnable generated loopback verification.
