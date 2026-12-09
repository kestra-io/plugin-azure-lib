package io.kestra.plugin.azure.shared.batch;

import com.microsoft.azure.AzureResponseBuilder;
import com.microsoft.azure.batch.BatchClient;
import com.microsoft.azure.batch.DetailLevel;
import com.microsoft.azure.batch.auth.BatchSharedKeyCredentials;
import com.microsoft.azure.batch.protocol.models.BatchErrorException;
import com.microsoft.azure.batch.protocol.models.CloudJob;
import com.microsoft.azure.batch.protocol.models.CloudTask;
import com.microsoft.azure.batch.protocol.models.JobState;
import com.microsoft.azure.batch.protocol.models.MetadataItem;
import com.microsoft.azure.batch.protocol.models.TaskExecutionResult;
import com.microsoft.azure.batch.protocol.models.TaskState;
import com.microsoft.azure.serializer.AzureJacksonAdapter;
import com.microsoft.rest.RestClient;
import com.microsoft.rest.RestException;
import com.microsoft.rest.protocol.ResponseBuilder;
import com.microsoft.rest.protocol.SerializerAdapter;
import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.runners.ScriptService;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.azure.shared.AzureProxyService;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

public class BatchService {
    public static BatchClient client(Property<String> endpoint, Property<String> account, Property<String> accessKey, RunContext runContext) throws IllegalVariableEvaluationException {
        return client(endpoint, account, accessKey, null, runContext);
    }

    public static BatchClient client(Property<String> endpoint, Property<String> account, Property<String> accessKey, ProxyConfiguration proxy, RunContext runContext) throws IllegalVariableEvaluationException {
        var credentials = new BatchSharedKeyCredentials(
                runContext.render(endpoint).as(String.class).orElseThrow(),
                runContext.render(account).as(String.class).orElseThrow(),
                runContext.render(accessKey).as(String.class).orElseThrow()
        );
        var restClientBuilder = new RestClient.Builder()
            .withBaseUrl(credentials.baseUrl())
            .withCredentials(credentials)
            .withSerializerAdapter(new AzureJacksonAdapter())
            .withResponseBuilderFactory(new BatchResponseBuilderFactory())
            .withRetryStrategy(BatchRetryInterceptor.DISABLED_SDK_RETRIES)
            .withInterceptor(new BatchRetryInterceptor());
        var resolvedProxy = AzureProxyService.resolve(runContext, proxy);
        if (resolvedProxy.isPresent()) {
            restClientBuilder.withProxy(AzureProxyService.okHttpProxy(resolvedProxy.get()));
            AzureProxyService.okHttpAuthenticator(resolvedProxy.get()).ifPresent(restClientBuilder::withProxyAuthenticator);
        }
        var restClient = restClientBuilder.build();
        return BatchClient.open(restClient, credentials.baseUrl());
    }

    private static final String ATTEMPT_LABEL = "kestra-taskrun-attempt";

    /**
     * Finds the job of an earlier attempt of the current task run, so a retried task can resume it.
     * The job keeps the id the user gave it, so that id is looked up first. Jobs created by the task runner
     * get a new random suffix on each attempt, so the generated job name prefix is looked up next.
     * Only a job that can still run is returned, see {@link #isResumable}.
     */
    public static Optional<CloudJob> findResumableJob(RunContext runContext, BatchClient client, String jobId) throws IOException {
        var cloudJob = findResumableJobByPrefix(runContext, client, jobId);
        if (cloudJob.isPresent()) {
            return cloudJob;
        }

        var jobName = ScriptService.jobName(runContext);
        return findResumableJobByPrefix(runContext, client, jobName.substring(0, jobName.lastIndexOf('-') + 1));
    }

    public static Optional<CloudJob> getExistingJob(RunContext runContext, BatchClient client, String baseJobName) throws IOException {
        return matchingJobs(runContext, client, baseJobName).stream().findFirst();
    }

    private static Optional<CloudJob> findResumableJobByPrefix(RunContext runContext, BatchClient client, String baseJobName) throws IOException {
        // newest first: the first one that can still run wins
        for (var cloudJob : matchingJobs(runContext, client, baseJobName)) {
            if (isResumable(client, cloudJob)) {
                return Optional.of(cloudJob);
            }
        }
        return Optional.empty();
    }

    /**
     * Jobs of an earlier attempt of the current task run whose id starts with the given name, newest first.
     */
    private static List<CloudJob> matchingJobs(RunContext runContext, BatchClient client, String baseJobName) throws IOException {
        var resumeLabels = new HashMap<>(ScriptService.labels(runContext, "kestra-", true, true));
        // a resumed task runs under a new attempt, so a job created by an earlier attempt must still match
        resumeLabels.remove(ATTEMPT_LABEL);
        var listJobsResponse = client.jobOperations().listJobs(new DetailLevel.Builder().withFilterClause("startswith(id, '" + baseJobName + "')").build());
        return listJobsResponse.stream()
            .filter(cloudJob -> hasAllLabels(resumeLabels, cloudJob.metadata()))
            .sorted((cloudJob1, cloudJob2) -> -cloudJob1.creationTime().compareTo(cloudJob2.creationTime()))
            .toList();
    }

    /**
     * Resuming a job must not only replay the outcome of the earlier attempt:
     * - a job that is not active (completed, terminating or deleting) is finished or going away, a retry would find
     *   it again and fail or report the same result (JobBeingDeleted, JobNotFound);
     * - an active job whose tasks all completed and one failed: Azure Batch keeps the job active after its tasks
     *   finish (no onAllTasksComplete), so a retry would wait on the old tasks and report the same failure.
     */
    private static boolean isResumable(BatchClient client, CloudJob cloudJob) throws IOException {
        if (cloudJob.state() != JobState.ACTIVE) {
            return false;
        }

        List<CloudTask> tasks;
        try {
            tasks = client.taskOperations().listTasks(cloudJob.id(), new DetailLevel.Builder().withSelectClause("id,state,executionInfo").build()).stream().toList();
        } catch (BatchErrorException e) {
            // the job is being deleted since the listing: nothing to resume
            if (isJobGone(e)) {
                return false;
            }
            throw e;
        }
        var allCompleted = !tasks.isEmpty() && tasks.stream().allMatch(task -> task.state() == TaskState.COMPLETED);
        var anyFailed = tasks.stream().anyMatch(task -> task.executionInfo() != null && task.executionInfo().result() == TaskExecutionResult.FAILURE);
        return !(allCompleted && anyFailed);
    }

    private static final Duration DISCARD_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration DISCARD_POLL_INTERVAL = Duration.ofSeconds(2);

    /**
     * A job that cannot be resumed (see {@link #findResumableJob}) keeps its id, and a job id is unique in a Batch account,
     * so a job created with the same id would fail with a conflict. This deletes the job of an earlier attempt of the
     * current task run that has exactly this id and waits until it is gone, so a new job can be created under that id.
     * Only a job carrying the run labels of the current task run is deleted, never another one.
     */
    public static void discardPreviousJob(RunContext runContext, BatchClient client, String jobId) throws IOException, InterruptedException {
        discardPreviousJob(runContext, client, jobId, DISCARD_TIMEOUT, DISCARD_POLL_INTERVAL);
    }

    static void discardPreviousJob(RunContext runContext, BatchClient client, String jobId, Duration timeout, Duration pollInterval) throws IOException, InterruptedException {
        var previous = matchingJobs(runContext, client, jobId).stream()
            .filter(cloudJob -> jobId.equals(cloudJob.id()))
            .findFirst();
        if (previous.isEmpty()) {
            return;
        }

        runContext.logger().info("Job '{}' of a previous attempt cannot be resumed (state {}), deleting it before creating a new one", jobId, previous.get().state());
        if (previous.get().state() != JobState.DELETING) {
            try {
                client.jobOperations().deleteJob(jobId);
            } catch (BatchErrorException e) {
                if (!isJobGone(e)) {
                    throw e;
                }
            }
        }

        var deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            try {
                client.jobOperations().getJob(jobId);
            } catch (BatchErrorException e) {
                if (isJobGone(e)) {
                    return;
                }
                throw e;
            }

            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("Job '" + jobId + "' of a previous attempt is still being deleted after " + timeout.toSeconds() + " seconds, retry later or use another job id");
            }
            Thread.sleep(pollInterval.toMillis());
        }
    }

    private static boolean isJobGone(BatchErrorException e) {
        var code = e.body() == null ? null : e.body().code();
        return "JobNotFound".equals(code) || "JobBeingDeleted".equals(code) || (e.response() != null && e.response().code() == 404);
    }

    private static boolean hasAllLabels(Map<String, String> resumeLabels, List<MetadataItem> metadata) {
        if (metadata == null) {
            return false;
        }
        var jobLabels = new HashMap<String, String>();
        metadata.forEach(item -> jobLabels.put(item.name(), item.value()));
        return resumeLabels.entrySet().stream().allMatch(label -> label.getValue().equals(jobLabels.get(label.getKey())));
    }

    private static final class BatchResponseBuilderFactory implements ResponseBuilder.Factory {
        private final AzureResponseBuilder.Factory delegate = new AzureResponseBuilder.Factory();

        @Override
        public <T, E extends RestException> ResponseBuilder<T, E> newInstance(SerializerAdapter<?> serializerAdapter) {
            // Match BatchClient.open(credentials), which throws rather than returning null for GET 404.
            return delegate.<T, E>newInstance(serializerAdapter).withThrowOnGet404(true);
        }
    }
}
