package nl.mpi.tla.flat.deposit;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;

/**
 * Passes only the events of one SIP, by the "sip" value of the logging context
 * (MDC), so that each deposit log holds just its own deposit.
 *
 * This was an expression in the generated logback configuration, but logback
 * dropped support for those in 1.5 and then ignores such a filter, which let
 * the lines of simultaneous deposits into each other's logs.
 */
public class SipLogFilter extends Filter<ILoggingEvent> {

    private String sip;

    /** Set by logback from the sip element in the configuration. */
    public void setSip(String sip) {
        this.sip = sip;
    }

    @Override
    public void start() {
        if (sip == null || sip.isBlank())
            addError("The SipLogFilter has no sip; it refuses all events");
        super.start();
    }

    @Override
    public FilterReply decide(ILoggingEvent event) {
        return sip != null && sip.equals(event.getMDCPropertyMap().get("sip"))
                ? FilterReply.NEUTRAL : FilterReply.DENY;
    }
}
