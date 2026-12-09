package com.example.payments.eod;

import com.example.payments.support.AbstractIntegrationIT;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.JobInstance;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.explore.JobExplorer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The jar started with the profile "eod", as the scheduler starts it: no web server, the job runs once at
 * startup, and the runner holds the exit code. 31 December 2019 is a date with no payment at all.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "payments.eod.business-date=2019-12-31")
@ActiveProfiles("eod")
class EndOfDayProfileIT extends AbstractIntegrationIT {

    @Autowired
    ApplicationContext context;
    @Autowired
    EndOfDayRunner runner;
    @Autowired
    JobExplorer history;

    @Test
    void theEodProfileRunsTheJobOnceWithoutAWebServerAndExitsWith0() {
        assertThat(context).isNotInstanceOf(WebServerApplicationContext.class);
        assertThat(runner.getExitCode()).isEqualTo(EndOfDayRunner.CLOSED);
        JobInstance closed = history.getJobInstance(EndOfDayJobConfig.JOB_NAME, new JobParametersBuilder()
                .addLocalDate(EndOfDayJobConfig.BUSINESS_DATE, LocalDate.of(2019, 12, 31)).toJobParameters());
        assertThat(closed).isNotNull();
        assertThat(history.getLastJobExecution(closed).getStatus()).isEqualTo(BatchStatus.COMPLETED);
    }
}
