package com.google.android.datatransport.cct;

import com.google.android.datatransport.runtime.Destination;

/**
 * Stands in for the Google upload destination MediaPipe names. It carries no address: nothing is
 * sent. See {@link com.google.android.datatransport.runtime.TransportRuntime}.
 */
public final class CCTDestination implements Destination {
    public static final CCTDestination INSTANCE = new CCTDestination();

    private CCTDestination() {}
}
