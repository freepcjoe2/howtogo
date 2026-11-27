package bili.dongsz.howtogo.api;

import bili.dongsz.howtogo.route.DestinationSource;
import net.minecraftforge.eventbus.api.Event;

/**
 * Posted once, on the first client tick, on the client thread, after every mod is constructed and client config is read.
 * Forge: extends net.minecraftforge.eventbus.api.Event and is posted on MinecraftForge.EVENT_BUS.
 * An addon may also subscribe from its own initialiser -- the registries behind this are open from the start. Do not register from a constructor: mod construction order is not a contract.
 * Client thread, so a handler may read config or inspect a loaded world. An id may be taken once; registering twice is refused.
 */
// The two halves are written out in full rather than interleaved: the only shared part would be the constructor and two delegating methods. Comments inside a condition must be // lines -- a block comment would close the /* the condition is written with.
public final class HowToGoRegistrationEvent extends Event {

    /** Constructed by this mod when it posts the event; addons only ever receive one. */
    public HowToGoRegistrationEvent() {
    }

    /** Contributes a destination source; see HowToGoApi.registerDestinationSource. */
    public void registerDestinationSource(DestinationSource source) {
        DestinationSources.register(source);
    }

    /** Contributes a self-check; see HowToGoApi.registerSelfCheck. */
    public void registerSelfCheck(SelfCheck check) {
        SelfChecks.register(check);
    }
}
