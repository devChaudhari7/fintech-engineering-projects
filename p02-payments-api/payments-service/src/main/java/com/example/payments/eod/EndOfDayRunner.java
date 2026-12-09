package com.example.payments.eod;

import com.example.payments.validation.CutOffPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;

/**
 * Runs the end-of-day job once and turns its result into the process exit code, which is all a batch
 * scheduler (cron, Control-M, a Kubernetes CronJob) looks at:
 *
 * <pre>
 *   0  the day is closed: no unprocessed payment (or this date was already closed by an earlier run)
 *   3  the day is closed, but some payments are still RECEIVED or VALIDATED: a person must look at them
 *   1  the job failed: run it again, it resumes at the step that failed
 * </pre>
 *
 * Only in profile "eod": the same jar is the API when started normally, and this one-shot job when
 * started with {@code --spring.profiles.active=eod} (PaymentsApplication then exits with this code).
 */
@Component
@Profile("eod")
public class EndOfDayRunner implements ApplicationRunner, ExitCodeGenerator {

    private static final Logger log = LoggerFactory.getLogger(EndOfDayRunner.class);

    public static final int CLOSED = 0;
    public static final int FAILED = 1;
    public static final int CLOSED_WITH_UNPROCESSED = 3;

    private final JobLauncher launcher;
    private final Job endOfDayJob;
    private final CutOffPolicy cutOff;
    private final Clock clock;
    private final LocalDate configuredDate;
    // FAILED until the job has said otherwise: an exception anywhere before the end must not exit with 0.
    private volatile int exitCode = FAILED;

    public EndOfDayRunner(JobLauncher launcher, Job endOfDayJob, CutOffPolicy cutOff, Clock clock,
                          @Value("${payments.eod.business-date:}") String configuredDate) {
        this.launcher = launcher;
        this.endOfDayJob = endOfDayJob;
        this.cutOff = cutOff;
        this.clock = clock;
        // Empty means "today"; a date (2026-12-09) closes that day, for example to catch up a missed run.
        this.configuredDate = configuredDate == null || configuredDate.isBlank()
                ? null
                : LocalDate.parse(configuredDate.strip());
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        LocalDate businessDate = configuredDate != null ? configuredDate : cutOff.today(clock.instant());
        // The business date is the job's identity: Spring Batch refuses to run a completed date twice, and
        // resumes a failed date where it stopped.
        JobParameters parameters = new JobParametersBuilder()
                .addLocalDate(EndOfDayJobConfig.BUSINESS_DATE, businessDate)
                .toJobParameters();
        try {
            exitCode = exitCodeOf(launcher.run(endOfDayJob, parameters));
        } catch (JobInstanceAlreadyCompleteException e) {
            log.warn("end of day {} was already completed by an earlier run: nothing to do", businessDate);
            exitCode = CLOSED;
        }
    }

    static int exitCodeOf(JobExecution execution) {
        int code;
        if (execution.getStatus() != BatchStatus.COMPLETED) {
            code = FAILED;
        } else if (EndOfDayJobConfig.UNPROCESSED.equals(execution.getExitStatus().getExitCode())) {
            code = CLOSED_WITH_UNPROCESSED;
        } else {
            code = CLOSED;
        }
        String description = execution.getExitStatus().getExitDescription();
        // A failed run's description is a whole stack trace: its first line says what went wrong.
        String reason = description == null || description.isBlank()
                ? ""
                : ": " + description.lines().findFirst().orElse("");
        LocalDate businessDate = execution.getJobParameters().getLocalDate(EndOfDayJobConfig.BUSINESS_DATE);
        log.info("end of day {}: {}{}; exit code {}", businessDate, execution.getExitStatus().getExitCode(), reason,
                code);
        return code;
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }
}
