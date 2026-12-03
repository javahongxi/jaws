package org.hongxi.jaws.cluster;

import org.hongxi.jaws.common.extension.Spi;
import org.hongxi.jaws.rpc.Reference;
import org.hongxi.jaws.rpc.Request;

import java.util.List;
import java.util.Set;

/**
 * Load balance SPI for selecting a provider reference per request.
 * <p>
 * An instance is bound to one consumer service: the registry notify thread
 * pushes the latest address list through {@link #onRefresh}, while business
 * threads call {@link #select} on every invocation — a retry-style caller
 * passes the references it has already tried so that each attempt re-runs
 * the strategy against the current view. Implementations must therefore be
 * thread-safe and treat the refreshed list as a whole replacement rather
 * than mutating it.
 * <p>
 * Created by shenhongxi on 2021/4/23.
 *
 * @see org.hongxi.jaws.cluster.loadbalance.AbstractLoadBalance
 */
@Spi
public interface LoadBalance<T> {

    /**
     * Refresh the candidate reference list after an address-list change.
     * Called on the registry notify thread; the given list must be taken
     * over as a whole and never modified in place afterwards.
     *
     * @param references the latest available references for this service
     */
    void onRefresh(List<Reference<T>> references);

    /**
     * Select a single available reference to serve the request.
     *
     * @param request the invocation to be routed
     * @return the selected reference
     * @throws org.hongxi.jaws.exception.JawsServiceException if no available reference exists
     */
    Reference<T> select(Request request);

    /**
     * Select a single available reference to serve the request, avoiding the
     * references already tried by a retry-style caller (e.g. failover picks a
     * fresh one per attempt). When every candidate is excluded the full list
     * is eligible again — a retry may repeat a reference rather than stall,
     * which is the only option left for a single-provider service.
     *
     * @param request  the invocation to be routed
     * @param excluded references already tried, may be empty
     * @return the selected reference
     * @throws org.hongxi.jaws.exception.JawsServiceException if no available reference exists
     */
    Reference<T> select(Request request, Set<Reference<T>> excluded);
}