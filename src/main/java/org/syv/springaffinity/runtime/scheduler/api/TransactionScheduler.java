package org.syv.springaffinity.runtime.scheduler.api;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletionStage;
import org.syv.springaffinity.operation.api.OperationDescriptor;

/** Contract for deferred transaction execution after resolution and admission. */
public interface TransactionScheduler {
    <T> CompletionStage<T> submit(OperationDescriptor descriptor, Callable<T> work);
}
