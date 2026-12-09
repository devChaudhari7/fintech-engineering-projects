package com.example.payments.eod;

import com.example.payments.validation.CutOffPolicy;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobInstance;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.repository.JobRestartException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The exit code a batch scheduler sees, for every way the end-of-day run can end. No Spring, no database. */
class EndOfDayRunnerTest {

    static final LocalDate TODAY = LocalDate.of(2026, 12, 9);

    final JobLauncher launcher = mock(JobLauncher.class);
    final Job job = mock(Job.class);
    final CutOffPolicy cutOff = mock(CutOffPolicy.class);
    final Clock clock = Clock.fixed(Instant.parse("2026-12-09T17:30:00Z"), ZoneOffset.UTC);

    @Test
    void aClosedDayExitsWith0() throws Exception {
        EndOfDayRunner runner = runnerEndingWith(BatchStatus.COMPLETED, ExitStatus.COMPLETED);

        runner.run(null);

        assertThat(runner.getExitCode()).isZero();
    }

    @Test
    void unprocessedPaymentsExitWith3() throws Exception {
        EndOfDayRunner runner = runnerEndingWith(BatchStatus.COMPLETED,
                new ExitStatus(EndOfDayJobConfig.UNPROCESSED, "2 payment(s)"));

        runner.run(null);

        assertThat(runner.getExitCode()).isEqualTo(3);
    }

    @Test
    void aFailedJobExitsWith1() throws Exception {
        EndOfDayRunner runner = runnerEndingWith(BatchStatus.FAILED, ExitStatus.FAILED);

        runner.run(null);

        assertThat(runner.getExitCode()).isEqualTo(1);
    }

    @Test
    void aDateThatWasAlreadyClosedExitsWith0() throws Exception {
        when(cutOff.today(any())).thenReturn(TODAY);
        when(launcher.run(eq(job), any())).thenThrow(new JobInstanceAlreadyCompleteException("already complete"));
        EndOfDayRunner runner = new EndOfDayRunner(launcher, job, cutOff, clock, "");

        runner.run(null);

        assertThat(runner.getExitCode()).isZero();
    }

    @Test
    void aJobThatCannotEvenStartLeavesExitCode1() throws Exception {
        when(cutOff.today(any())).thenReturn(TODAY);
        when(launcher.run(eq(job), any())).thenThrow(new JobRestartException("cannot restart"));
        EndOfDayRunner runner = new EndOfDayRunner(launcher, job, cutOff, clock, "");

        assertThatThrownBy(() -> runner.run(null)).isInstanceOf(JobRestartException.class);
        assertThat(runner.getExitCode()).isEqualTo(1);
    }

    @Test
    void withoutAConfiguredDateTheRunClosesTodayInTheBanksTimeZone() throws Exception {
        EndOfDayRunner runner = runnerEndingWith(BatchStatus.COMPLETED, ExitStatus.COMPLETED);

        runner.run(null);

        assertThat(closedDate()).isEqualTo(TODAY);
        verify(cutOff).today(clock.instant());
    }

    @Test
    void aConfiguredDateIsClosedInsteadOfToday() throws Exception {
        when(launcher.run(eq(job), any())).thenReturn(execution(LocalDate.of(2026, 12, 7),
                BatchStatus.COMPLETED, ExitStatus.COMPLETED));
        EndOfDayRunner runner = new EndOfDayRunner(launcher, job, cutOff, clock, " 2026-12-07 ");

        runner.run(null);

        assertThat(closedDate()).isEqualTo(LocalDate.of(2026, 12, 7));
        verifyNoInteractions(cutOff);
    }

    @Test
    void aMistypedDateStopsTheRunBeforeAnythingHappens() {
        assertThatThrownBy(() -> new EndOfDayRunner(launcher, job, cutOff, clock, "09/12/2026"))
                .isInstanceOf(DateTimeParseException.class);
        verifyNoInteractions(launcher);
    }

    private EndOfDayRunner runnerEndingWith(BatchStatus status, ExitStatus exitStatus) throws Exception {
        when(cutOff.today(any())).thenReturn(TODAY);
        when(launcher.run(eq(job), any())).thenReturn(execution(TODAY, status, exitStatus));
        return new EndOfDayRunner(launcher, job, cutOff, clock, "");
    }

    private LocalDate closedDate() throws Exception {
        ArgumentCaptor<JobParameters> parameters = ArgumentCaptor.forClass(JobParameters.class);
        verify(launcher).run(eq(job), parameters.capture());
        return parameters.getValue().getLocalDate(EndOfDayJobConfig.BUSINESS_DATE);
    }

    private static JobExecution execution(LocalDate day, BatchStatus status, ExitStatus exitStatus) {
        JobParameters parameters = new JobParametersBuilder()
                .addLocalDate(EndOfDayJobConfig.BUSINESS_DATE, day).toJobParameters();
        JobExecution execution = new JobExecution(new JobInstance(1L, EndOfDayJobConfig.JOB_NAME), 1L, parameters);
        execution.setStatus(status);
        execution.setExitStatus(exitStatus);
        return execution;
    }
}
