import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';

// 409 (seat taken) is an expected outcome here, not a failure
http.setResponseCallback(http.expectedStatuses({ min: 200, max: 299 }, 409));

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const JSON_HEADERS = { 'Content-Type': 'application/json' };

const created = new Counter('bookings_created');
const conflicts = new Counter('bookings_conflict');
const serverErrors = new Counter('bookings_server_error');

export const options = {
    scenarios: {
        rush: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: '10s', target: 100 },
                { duration: '30s', target: 100 },
                { duration: '5s', target: 0 },
            ],
        },
    },
    thresholds: {
        bookings_server_error: ['count==0'],
        http_req_duration: ['p(95)<500'],
    },
};

function post(path, body, headers) {
    return http.post(BASE + path, body === null ? null : JSON.stringify(body),
        { headers: Object.assign({}, JSON_HEADERS, headers || {}) });
}

export function setup() {
    const venue = post('/api/venues', { name: 'Load Arena', city: 'Colombo' }).json();
    post(`/api/venues/${venue.id}/seats`, { section: 'A', rows: 10, seatsPerRow: 50 });
    const event = post('/api/events', {
        venueId: venue.id, name: 'Load Test',
        startsAt: '2026-12-20T19:00:00+05:30', priceCents: 5000,
    }).json();
    post(`/api/events/${event.id}/publish`, null);

    const userIds = [];
    for (let i = 0; i < 100; i++) {
        userIds.push(post('/api/users', { email: `load-${Date.now()}-${i}@test.com` }).json().id);
    }
    const seatIds = http.get(`${BASE}/api/events/${event.id}/seats?status=AVAILABLE`)
        .json().map((s) => s.id);

    console.log(`eventId=${event.id} seats=${seatIds.length}`);
    return { eventId: event.id, userIds, seatIds };
}

function pickSeats(all, n) {
    const picks = new Set();
    while (picks.size < n) picks.add(all[Math.floor(Math.random() * all.length)]);
    return Array.from(picks);
}

export default function (data) {
    const userId = String(data.userIds[(__VU - 1) % data.userIds.length]);
    const auth = { 'X-User-Id': userId };
    const n = 1 + Math.floor(Math.random() * 4);

    const res = post(`/api/events/${data.eventId}/bookings`,
        { eventSeatIds: pickSeats(data.seatIds, n) }, auth);

    if (res.status === 201) {
        created.add(1);
        const id = res.json().id;
        if (Math.random() < 0.6) {
            const c = post(`/api/bookings/${id}/confirm`, null, auth);
            check(c, { 'confirm ok': (r) => r.status === 200 });
        } else {                                   // cancelling returns seats to the pool
            const d = http.del(`${BASE}/api/bookings/${id}`, null, { headers: auth });
            check(d, { 'cancel ok': (r) => r.status === 200 });
        }
    } else if (res.status === 409) {
        conflicts.add(1);
    } else {
        serverErrors.add(1);
    }
    sleep(0.1);
}