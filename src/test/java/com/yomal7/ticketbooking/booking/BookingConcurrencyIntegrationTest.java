package com.yomal7.ticketbooking.booking;


import com.yomal7.ticketbooking.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import com.yomal7.ticketbooking.TestcontainersConfiguration;
import org.springframework.context.annotation.Import;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Random;

import java.util.List;
import java.util.stream.IntStream;
import org.springframework.http.ResponseEntity;
import java.util.Collections;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class BookingConcurrencyIntegrationTest extends AbstractIntegrationTest {

    @Test
    void fiftyUsersRaceForOneSeat_exactlyOneWins() throws Exception {
        long eventId = publishedEvent(1, 1);
        long seatId = allAvailable(eventId).getFirst();
        List<Long> users = IntStream.range(0, 50).mapToObj(i -> createUser()).toList();

        List<Integer> statuses = runConcurrently(50, i ->
                tryBooking(eventId, users.get(i), List.of(seatId)).getStatusCode().value());

        assertThat(statuses.stream().filter(s -> s == 201).count()).isEqualTo(1);
        assertThat(statuses.stream().filter(s -> s == 409).count()).isEqualTo(49);

        Integer held = jdbc.queryForObject(
                "SELECT count(*) FROM event_seats WHERE event_id = ? AND status = 'HELD'",
                Integer.class, eventId);
        Integer bookings = jdbc.queryForObject(
                "SELECT count(*) FROM bookings WHERE event_id = ?", Integer.class, eventId);
        assertThat(held).isEqualTo(1);
        assertThat(bookings).isEqualTo(1);
    }

    @Test
    void overlappingRequestsNeverOversell() throws Exception {
        long eventId = publishedEvent(1, 10);
        List<Long> seats = allAvailable(eventId);
        List<Long> users = IntStream.range(0, 30).mapToObj(i -> createUser()).toList();

        List<ResponseEntity<String>> results = runConcurrently(30, i -> {
            List<Long> pick = new ArrayList<>(seats);
            Collections.shuffle(pick, new Random(i));          // different ID order per request
            return tryBooking(eventId, users.get(i), pick.subList(0, 3));
        });

        assertThat(results).allSatisfy(r ->
                assertThat(r.getStatusCode().value()).isIn(201, 409));
        long winners = results.stream().filter(r -> r.getStatusCode().value() == 201).count();

        Integer held = jdbc.queryForObject(
                "SELECT count(*) FROM event_seats WHERE event_id = ? AND status = 'HELD'",
                Integer.class, eventId);
        assertThat(winners).isBetween(1L, 3L);          // 10 seats / 3 per booking
        assertThat(held).isEqualTo((int) winners * 3);  // every held seat belongs to a winner
    }

    @Test
    void concurrentConfirmsAreIdempotent() throws Exception {
        long eventId = publishedEvent(1, 1);
        long userId = createUser();
        long bookingId = idOf(tryBooking(eventId, userId, allAvailable(eventId)).getBody());

        List<Integer> codes = runConcurrently(2, i -> confirm(bookingId, userId).getStatusCode().value());

        assertThat(codes).allMatch(c -> c == 200);
    }

    @Test
    void concurrentConfirmAndCancelLeaveConsistentState() throws Exception {
        for (int round = 0; round < 30; round++) {
            long eventId = publishedEvent(1, 1);
            long userId = createUser();
            long bookingId = idOf(tryBooking(eventId, userId, allAvailable(eventId)).getBody());

            runConcurrently(2, i -> i == 0 ? confirm(bookingId, userId) : cancel(bookingId, userId));

            String booking = jdbc.queryForObject(
                    "SELECT status FROM bookings WHERE id = ?", String.class, bookingId);
            String seat = jdbc.queryForObject(
                    "SELECT status FROM event_seats WHERE event_id = ?", String.class, eventId);
            assertThat(booking.equals("CONFIRMED") ? seat.equals("BOOKED") : seat.equals("AVAILABLE"))
                    .as("round %d: booking=%s seat=%s", round, booking, seat).isTrue();
        }
    }
}