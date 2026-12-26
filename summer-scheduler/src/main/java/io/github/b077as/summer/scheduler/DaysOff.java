package io.github.b077as.summer.scheduler;

import java.time.LocalDate;

/**
 * Days on which a schedule does not run: public holidays, the week the company is closed. A component that implements it is
 * known by its class name, {@code ItalianHolidays} as {@code italian-holidays}:
 *
 * <pre>{@code
 * @Component
 * class ItalianHolidays implements DaysOff {
 *     @Override
 *     public boolean includes(LocalDate day) {
 *         return MonthDay.from(day).equals(MonthDay.of(8, 15));
 *     }
 * }
 *
 * @Daily("09:00")
 * @Except(ItalianHolidays.class)
 * void openShop() {
 *     ...
 * }
 * }</pre>
 *
 * A time that falls on such a day is left out, not moved. It is asked again when the time comes, so the answer may change.
 * It is asked often, for many days at once: keep the days in memory. If it throws, the job runs as if there were no days off.
 */
@FunctionalInterface
public interface DaysOff {
    boolean includes(LocalDate day);
}
