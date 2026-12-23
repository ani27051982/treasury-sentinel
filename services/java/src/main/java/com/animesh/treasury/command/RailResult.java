// Author: Animesh Kumar Dubey
package com.animesh.treasury.command;

/** What is known about a command after a call. */
public record RailResult(RailCommand.Status status, String reference, String detail) {
    static RailResult done(String reference) {
        return new RailResult(RailCommand.Status.DONE, reference, null);
    }

    static RailResult refused(String why) {
        return new RailResult(RailCommand.Status.REFUSED, null, why);
    }

    /** It certainly did nothing, so another attempt is safe. */
    static RailResult voided(String why) {
        return new RailResult(RailCommand.Status.VOID, null, why);
    }

    /** It may have been carried out. The rail has to be asked. */
    static RailResult unknown(String why) {
        return new RailResult(RailCommand.Status.UNKNOWN, null, why);
    }

    boolean conclusive() {
        return status.isFinal();
    }
}
