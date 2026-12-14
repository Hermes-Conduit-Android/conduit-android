package app.conduit.android.data

import app.conduit.android.net.RpcError

/**
 * A manual compression Hermes discarded because the chat moved while it
 * summarized: the authority fences the commit on the revision the request
 * named (`revision_conflict`), and the one retry with the fresh fences the
 * refusal carried moved too. Nothing was compressed; asking again is safe.
 */
class CompressConflictException(cause: RpcError) :
    IllegalStateException(tr("The chat changed while it was compressing. Try again."), cause)
