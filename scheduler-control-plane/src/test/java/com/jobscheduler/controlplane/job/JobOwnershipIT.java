package com.jobscheduler.controlplane.job;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.JobStatus;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;

class JobOwnershipIT extends JobApiTest {

    @Test
    void foreignJobCannotBeRead() throws Exception {
        checkForeignJobCannotBeRead();
    }

    @Test
    void foreignHistoryCannotBeRead() throws Exception {
        checkForeignHistoryCannotBeRead();
    }

    @Test
    void listContainsOnlyOwnJobs() throws Exception {
        checkListContainsOnlyOwnJobs();
    }

    @Test
    void foreignJobCannotBeCancelled() throws Exception {
        checkForeignJobCannotBeCancelled();
    }

    @Test
    void foreignJobCannotBeDeleted() throws Exception {
        checkForeignJobCannotBeDeleted();
    }

    @Test
    void foreignJobCannotBeUpdated() throws Exception {
        checkForeignJobCannotBeUpdated();
    }

    @Test
    void foreignJobsLookMissingWhateverTheirState() throws Exception {
        String id = submitted(asha);
        for (JobStatus status : new JobStatus[] {JobStatus.RUNNING, JobStatus.SUCCEEDED}) {
            jdbc.sql("UPDATE jobs SET status = 'SCHEDULED', worker_id = NULL, lease_expires_at = NULL, "
                    + "deadline_at = NULL").update();
            setState(id, status);
            assertProblem(cancel(ravi, id), 404, "NOT_FOUND");
            assertProblem(update(ravi, id, Map.of("version", 9)), 404, "NOT_FOUND");
        }
        setState(submitted(asha), JobStatus.QUEUED);
        assertProblem(delete(ravi, id), 404, "NOT_FOUND");
    }

    @Test
    void administratorReadsEveryJob() throws Exception {
        String first = submitted(asha);
        String second = submitted(ravi);
        addExecution(first, 1, "FAILED", "error");

        assertThat(ids(get(JOBS, admin))).containsExactly(second, first);
        assertThat(job(admin, first).path("ownerId").asString()).isEqualTo(ashaUser.getId().toString());
        assertThat(body(get(JOBS + "/" + first + "/executions", admin)).path("items")).hasSize(1);
    }

    @Test
    void administratorCannotChangeAJobOfSomeoneElse() throws Exception {
        String id = submitted(asha);

        assertProblem(update(admin, id, Map.of("version", 0, "priority", 9)), 403, "ACCESS_DENIED");
        assertProblem(cancel(admin, id), 403, "ACCESS_DENIED");
        setState(id, JobStatus.SUCCEEDED);
        assertProblem(delete(admin, id), 403, "ACCESS_DENIED");

        assertThat(job(asha, id).path("priority").asInt()).isEqualTo(5);
        assertProblem(cancel(admin, UUID.randomUUID().toString()), 404, "NOT_FOUND");
    }

    @Test
    void administratorManagesOwnJobsNormally() throws Exception {
        String id = submitted(admin);

        assertThat(cancel(admin, id).getStatus()).isEqualTo(200);
        assertThat(delete(admin, id).getStatus()).isEqualTo(204);
    }

    @Test
    void everyEndpointRequiresAToken() throws Exception {
        String path = JOBS + "/" + submitted(asha);
        for (Map.Entry<HttpMethod, String> endpoint : Map.of(HttpMethod.GET, path, HttpMethod.PATCH, path,
                HttpMethod.DELETE, path, HttpMethod.POST, path + "/cancel").entrySet()) {
            MockHttpServletResponse response =
                    mvc.method(endpoint.getKey()).uri(endpoint.getValue()).exchange().getResponse();
            assertProblem(response, 401, "AUTHENTICATION_REQUIRED");
        }
        assertProblem(post(JOBS, request()), 401, "AUTHENTICATION_REQUIRED");
        assertProblem(get(path + "/executions", null), 401, "AUTHENTICATION_REQUIRED");
    }
}
