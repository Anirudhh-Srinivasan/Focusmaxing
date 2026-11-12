import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { after, before, beforeEach, describe, test } from 'node:test';
import { assertFails, assertSucceeds, initializeTestEnvironment } from '@firebase/rules-unit-testing';
import {
  collection, deleteDoc, deleteField, doc, getDoc, getDocs, increment,
  limit, orderBy, query, runTransaction, serverTimestamp, setDoc, setLogLevel,
  Timestamp, updateDoc, where, writeBatch,
} from 'firebase/firestore';
import {
  deleteObject, getBytes, getDownloadURL, getMetadata, listAll, ref,
  updateMetadata, uploadBytes,
} from 'firebase/storage';

// Never fall through to a real Firebase project, even with local credentials.
const projectId = 'demo-focusmaxxing-security';
const bucket = `gs://${projectId}.appspot.com`;
const code = 'ABC123';
let env;
setLogLevel('silent');

function emulatorAddress(variable) {
  const value = process.env[variable];
  assert.ok(value, `${variable} is required; run npm test to start both emulators`);
  const [host, port] = value.split(':');
  assert.ok(['127.0.0.1', 'localhost'].includes(host), `${variable} must be loopback`);
  assert.ok(Number.isInteger(Number(port)) && Number(port) > 0, 'valid emulator port required');
  return { host, port: Number(port) };
}

const profile = (uid, overrides = {}) => ({
  username: `${uid}_name`, isGuest: uid === 'guest', dawgRank: 'Bronze',
  rp: 0, xp: 0, streak: 0, battlesPlayed: 0, sessionsPlayed: 0,
  soloPointsToday: 0, createdAt: serverTimestamp(), ...overrides,
});
const room = (overrides = {}) => ({
  code, name: 'Study together', hostId: 'alice', isPublic: true,
  capacity: 3, playerCount: 1, status: 'waiting', createdAt: serverTimestamp(), ...overrides,
});
const player = (uid, overrides = {}) => ({
  uid, username: `${uid}_name`, rank: 'Bronze', joinedAt: serverTimestamp(), ...overrides,
});
const friendRequest = (from = 'alice', to = 'bob', overrides = {}) => ({
  fromUid: from, fromUsername: `${from}_name`, toUid: to, toUsername: `${to}_name`,
  status: 'pending', createdAt: serverTimestamp(), ...overrides,
});
const context = (uid, provider = uid === 'guest' ? 'anonymous' : 'password') =>
  env.authenticatedContext(uid, { firebase: { sign_in_provider: provider } });
const db = (uid, provider) => context(uid, provider).firestore();
const userRef = (store, uid) => doc(store, 'users', uid);
const roomRef = (store) => doc(store, 'rooms', code);
const playerRef = (store, uid) => doc(store, 'rooms', code, 'players', uid);
const edgeRef = (store, uid, other) => doc(store, 'users', uid, 'friends', other);
const requestRef = (store, from = 'alice', to = 'bob') => doc(store, 'friendRequests', `${from}_${to}`);

async function seedRoom(members = ['alice'], overrides = {}) {
  await env.withSecurityRulesDisabled(async (ctx) => {
    const store = ctx.firestore();
    const batch = writeBatch(store);
    batch.set(roomRef(store), room({ playerCount: members.length, ...overrides }));
    for (const uid of members) batch.set(playerRef(store, uid), player(uid));
    await batch.commit();
  });
}

function claimProfile(store, uid, overrides = {}, reservation = {}) {
  const data = profile(uid, overrides);
  const batch = writeBatch(store);
  batch.set(userRef(store, uid), data);
  batch.set(doc(store, 'usernames', data.username), { uid, createdAt: serverTimestamp(), ...reservation });
  return batch.commit();
}

function createRoom(store, overrides = {}, playerOverrides = {}, uid = 'alice') {
  const batch = writeBatch(store);
  batch.set(roomRef(store), room(overrides));
  batch.set(playerRef(store, uid), player(uid, playerOverrides));
  return batch.commit();
}

function joinRoom(store, uid, count, playerOverrides = {}, roomOverrides = {}) {
  const batch = writeBatch(store);
  batch.set(playerRef(store, uid), player(uid, playerOverrides));
  batch.update(roomRef(store), { playerCount: count, ...roomOverrides });
  return batch.commit();
}

function leaveRoom(store, uid, count, hostId) {
  const batch = writeBatch(store);
  batch.delete(playerRef(store, uid));
  if (count === 0) batch.delete(roomRef(store));
  else batch.update(roomRef(store), { playerCount: count, ...(hostId === undefined ? {} : { hostId }) });
  return batch.commit();
}

function accept(store, from = 'alice', to = 'bob', edgeOverrides = {}) {
  const batch = writeBatch(store);
  batch.update(requestRef(store, from, to), { status: 'accepted' });
  batch.set(edgeRef(store, from, to), { uid: to, ...edgeOverrides });
  batch.set(edgeRef(store, to, from), { uid: from });
  return batch.commit();
}

function removeFriend(store, from = 'alice', to = 'bob') {
  const batch = writeBatch(store);
  batch.delete(edgeRef(store, from, to));
  batch.delete(edgeRef(store, to, from));
  return batch.commit();
}

async function pendingRequest(from = 'alice', to = 'bob') {
  await assertSucceeds(setDoc(requestRef(db(from), from, to), friendRequest(from, to)));
}

before(async () => {
  env = await initializeTestEnvironment({
    projectId,
    firestore: {
      ...emulatorAddress('FIRESTORE_EMULATOR_HOST'),
      rules: await readFile(new URL('../../firestore.rules', import.meta.url), 'utf8'),
    },
    storage: {
      ...emulatorAddress('FIREBASE_STORAGE_EMULATOR_HOST'),
      rules: await readFile(new URL('../../storage.rules', import.meta.url), 'utf8'),
    },
  });
});

beforeEach(async () => {
  await env.clearFirestore();
  await env.clearStorage();
  await env.withSecurityRulesDisabled(async (ctx) => {
    const store = ctx.firestore();
    const batch = writeBatch(store);
    for (const uid of ['alice', 'bob', 'carol', 'dave', 'guest']) {
      batch.set(userRef(store, uid), profile(uid));
      batch.set(doc(store, 'usernames', `${uid}_name`), { uid, createdAt: serverTimestamp() });
    }
    await batch.commit();
  });
});

after(async () => { await env?.cleanup(); });

describe('profiles and immutable atomic username claims', () => {
  for (const [uid, provider] of [['newuser', 'password'], ['newgoogle', 'google.com'], ['newguest', 'anonymous']]) {
    test(`creates the real Android profile/reservation shape for ${provider}`, async () => {
      const store = db(uid, provider);
      await assertSucceeds(claimProfile(store, uid, { isGuest: provider === 'anonymous' }));
      const saved = (await getDoc(userRef(store, uid))).data();
      assert.equal(saved.xp, 0);
      assert.equal(saved.dawgRank, 'Bronze');
      assert.equal(saved.isGuest, provider === 'anonymous');
      assert.ok(saved.createdAt instanceof Timestamp);
    });
  }

  for (const [field, value] of Object.entries({
    xp: 1, rp: -1, streak: 7, battlesPlayed: 1, sessionsPlayed: 1,
    soloPointsToday: 1, dawgRank: 'Diamond', admin: true,
    lastCountedSessionDate: '2026-11-12', soloPointsDate: '2026-11-12',
    customClaims: { admin: true }, battleWins: 1,
  })) {
    test(`denies initial forged ${field}`, async () => {
      await assertFails(claimProfile(db('newuser'), 'newuser', { [field]: value }));
    });
  }
  for (const [label, overrides] of [
    ['float counter', { xp: 0.5 }], ['string counter', { rp: '0' }],
    ['boolean counter', { streak: false }], ['string guest', { isGuest: 'false' }],
    ['old timestamp', { createdAt: Timestamp.fromMillis(1) }],
    ['uppercase username', { username: 'Invalid' }], ['short username', { username: 'ab' }],
    ['long username', { username: 'x'.repeat(21) }],
  ]) {
    test(`denies ${label}`, async () => {
      await assertFails(claimProfile(db('newuser'), 'newuser', overrides));
    });
  }

  test('requires every baseline field', async () => {
    const store = db('newuser');
    for (const field of Object.keys(profile('newuser'))) {
      const data = profile('newuser');
      delete data[field];
      const batch = writeBatch(store);
      batch.set(userRef(store, 'newuser'), data);
      batch.set(doc(store, 'usernames', 'newuser_name'), { uid: 'newuser', createdAt: serverTimestamp() });
      await assertFails(batch.commit());
    }
  });

  test('guest flag must match provider on creation in both directions', async () => {
    await assertFails(claimProfile(db('newguest', 'anonymous'), 'newguest', { isGuest: false }));
    await assertFails(claimProfile(db('newuser'), 'newuser', { isGuest: true }));
    await assertFails(claimProfile(env.unauthenticatedContext().firestore(), 'newuser'));
    await assertFails(claimProfile(db('alice'), 'newuser'));
  });

  test('missing provider claim fails closed', async () => {
    const store = env.authenticatedContext('newuser', { firebase: {} }).firestore();
    await assertFails(claimProfile(store, 'newuser'));
  });

  test('profile-only, reservation-only and mismatched reservations are denied', async () => {
    const store = db('newuser');
    await assertFails(setDoc(userRef(store, 'newuser'), profile('newuser')));
    await assertFails(setDoc(doc(store, 'usernames', 'newuser_name'), { uid: 'newuser', createdAt: serverTimestamp() }));
    await assertFails(claimProfile(store, 'newuser', {}, { uid: 'alice' }));
    await assertFails(claimProfile(store, 'newuser', {}, { extra: true }));
    await assertFails(claimProfile(store, 'newuser', {}, { createdAt: Timestamp.fromMillis(1) }));
    const batch = writeBatch(store);
    batch.set(userRef(store, 'newuser'), profile('newuser'));
    batch.set(doc(store, 'usernames', 'different_name'), { uid: 'newuser', createdAt: serverTimestamp() });
    await assertFails(batch.commit());
  });

  test('cannot take an existing username or claim multiple aliases atomically', async () => {
    await assertFails(claimProfile(db('newuser'), 'newuser', { username: 'alice_name' }));
    const store = db('newuser');
    const batch = writeBatch(store);
    batch.set(userRef(store, 'newuser'), profile('newuser'));
    for (const name of ['newuser_name', 'extra_alias']) {
      batch.set(doc(store, 'usernames', name), { uid: 'newuser', createdAt: serverTimestamp() });
    }
    await assertFails(batch.commit());
  });

  test('username/profile cannot be renamed, removed or reserved again', async () => {
    const store = db('alice');
    await assertFails(updateDoc(userRef(store, 'alice'), { username: 'new_name' }));
    await assertFails(deleteDoc(userRef(store, 'alice')));
    await assertFails(updateDoc(doc(store, 'usernames', 'alice_name'), { uid: 'bob' }));
    await assertFails(deleteDoc(doc(store, 'usernames', 'alice_name')));
    await assertFails(setDoc(doc(store, 'usernames', 'alias_name'), { uid: 'alice', createdAt: serverTimestamp() }));
    await assertFails(claimProfile(store, 'alice'));
  });

  test('linked guest needs a refreshed provider token for the narrow isGuest update', async () => {
    await assertFails(updateDoc(userRef(db('guest', 'anonymous'), 'guest'), { isGuest: false }));
    const refreshed = db('guest', 'google.com');
    await assertSucceeds(updateDoc(userRef(refreshed, 'guest'), { isGuest: false }));
    assert.equal((await getDoc(userRef(refreshed, 'guest'))).data().isGuest, false);
    await assertFails(updateDoc(userRef(refreshed, 'guest'), { isGuest: true }));
    await assertFails(updateDoc(userRef(db('bob'), 'guest'), { isGuest: false }));
  });

  test('linking preserves all existing server progression and privileged fields', async () => {
    const trusted = {
      xp: 20000, rp: 25, dawgRank: 'Diamond', streak: 12, sessionsPlayed: 50,
      lastCountedSessionDate: '2026-11-11', soloPointsDate: '2026-11-11',
      soloPointsToday: 50, serverRevision: 7,
    };
    await env.withSecurityRulesDisabled((ctx) => updateDoc(userRef(ctx.firestore(), 'guest'), trusted));
    const store = db('guest', 'password');
    await assertSucceeds(updateDoc(userRef(store, 'guest'), { isGuest: false }));
    const saved = (await getDoc(userRef(store, 'guest'))).data();
    for (const [key, value] of Object.entries(trusted)) assert.equal(saved[key], value);
    await assertFails(updateDoc(userRef(store, 'guest'), { serverRevision: 8 }));
  });

  for (const [field, value] of Object.entries({
    xp: 10000, rp: 100, dawgRank: 'Diamond', streak: 30, battlesPlayed: 10,
    sessionsPlayed: 10, soloPointsToday: 500, lastCountedSessionDate: '2026-11-12',
    soloPointsDate: '2026-11-12', createdAt: serverTimestamp(), isAdmin: true,
  })) {
    test(`cannot mutate trusted ${field}, even alongside account linking`, async () => {
      const store = db('guest', 'password');
      await assertFails(updateDoc(userRef(store, 'guest'), { isGuest: false, [field]: value }));
    });
  }

  test('cannot remove protected fields with a replacement or deleteField', async () => {
    const store = db('alice');
    await assertFails(setDoc(userRef(store, 'alice'), { isGuest: false }));
    await assertFails(updateDoc(userRef(store, 'alice'), { xp: deleteField() }));
  });

  test('profile directory and exact username lookup work, unauthenticated access/reservation listing do not', async () => {
    await assertSucceeds(getDoc(userRef(db('bob'), 'alice')));
    await assertSucceeds(getDoc(doc(db('bob'), 'usernames', 'alice_name')));
    await assertFails(getDocs(collection(db('bob'), 'usernames')));
    await assertFails(getDoc(userRef(env.unauthenticatedContext().firestore(), 'alice')));
  });
});

describe('trusted sessions and server-only collections', () => {
  test('Admin-style session/progression writes are readable only by their owner', async () => {
    await env.withSecurityRulesDisabled(async (ctx) => {
      const store = ctx.firestore();
      const batch = writeBatch(store);
      batch.update(userRef(store, 'alice'), { xp: 4000, dawgRank: 'Gold', sessionsPlayed: 1 });
      batch.set(doc(store, 'users/alice/sessions/session-one'), {
        sessionId: 'session-one', totalPoints: 100, xpAfter: 4000,
        rankAfter: 'Gold', endedAtMs: 12345, segments: [],
      });
      await batch.commit();
    });
    const alice = db('alice');
    assert.equal((await getDoc(userRef(alice, 'alice'))).data().xp, 4000);
    await assertSucceeds(getDocs(query(collection(alice, 'users/alice/sessions'), orderBy('endedAtMs', 'desc'), limit(50))));
    await assertFails(getDoc(doc(db('bob'), 'users/alice/sessions/session-one')));
    await assertFails(getDocs(collection(db('bob'), 'users/alice/sessions')));
    await assertFails(updateDoc(doc(alice, 'users/alice/sessions/session-one'), { totalPoints: 99999 }));
    await assertFails(deleteDoc(doc(alice, 'users/alice/sessions/session-one')));
  });

  test('forged solo finish transaction is completely rejected', async () => {
    const store = db('alice');
    const batch = writeBatch(store);
    batch.set(doc(store, 'users/alice/sessions/forged'), { totalPoints: 9999, xpAfter: 9999, counted: true });
    batch.update(userRef(store, 'alice'), { xp: 9999, sessionsPlayed: 1 });
    await assertFails(batch.commit());
    assert.equal((await getDoc(userRef(store, 'alice'))).data().xp, 0);
    assert.equal((await getDoc(doc(store, 'users/alice/sessions/forged'))).exists(), false);
    await assertFails(setDoc(doc(store, 'users/alice/sessions/forged'), { totalPoints: 9999 }));
  });

  for (const path of [
    'backendSessions/secret', 'backendMaterials/private-one', 'backendUsers/alice', 'backendHealth/probe',
    'materials/private-one', 'activeSessions/secret', 'sessions/secret',
    'checkpoints/secret', 'settlements/secret', 'rooms/ABC123/settlements/secret',
    'users/alice/activeSessions/secret', 'users/alice/sessions/s/checkpoints/c',
    '_private/secret', 'futureCollections/secret',
  ]) {
    test(`denies client reads and writes to backend path ${path}`, async () => {
      await env.withSecurityRulesDisabled((ctx) => setDoc(doc(ctx.firestore(), path), { ownerUid: 'alice', secret: true }));
      const target = doc(db('alice'), path);
      await assertFails(getDoc(target));
      await assertFails(setDoc(target, { ownerUid: 'alice', secret: false }));
      await assertFails(deleteDoc(target));
    });
  }
});

describe('waiting rooms and atomic membership invariants', () => {
  test('creates a room and its host together with exact Android fields', async () => {
    const store = db('alice');
    await assertSucceeds(createRoom(store));
    assert.equal((await getDoc(roomRef(store))).data().playerCount, 1);
    assert.equal((await getDocs(collection(store, 'rooms', code, 'players'))).size, 1);
  });

  for (const [label, overrides] of [
    ['capacity two', { capacity: 2 }], ['capacity four', { capacity: 4 }],
    ['string capacity', { capacity: '3' }], ['zero players', { playerCount: 0 }],
    ['three initial players', { playerCount: 3 }], ['float players', { playerCount: 1.5 }],
    ['different host', { hostId: 'bob' }], ['different code', { code: 'DEF456' }],
    ['client battle status', { status: 'studying' }], ['empty name', { name: '' }],
    ['blank name', { name: '   ' }], ['oversize name', { name: 'x'.repeat(101) }],
    ['nonboolean visibility', { isPublic: 'true' }], ['past creation', { createdAt: Timestamp.fromMillis(1) }],
    ['frozen battle ids', { battleMemberIds: ['alice'] }], ['extra field', { admin: true }],
  ]) {
    test(`denies room creation with ${label}`, async () => {
      await assertFails(createRoom(db('alice'), overrides));
    });
  }

  test('requires all room fields and a six uppercase alphanumeric code', async () => {
    const store = db('alice');
    for (const field of Object.keys(room())) {
      const data = room();
      delete data[field];
      const batch = writeBatch(store);
      batch.set(roomRef(store), data);
      batch.set(playerRef(store, 'alice'), player('alice'));
      await assertFails(batch.commit());
    }
    for (const badCode of ['abc123', 'ABC12', 'ABC1234', 'ABC!23']) {
      const batch = writeBatch(store);
      batch.set(doc(store, 'rooms', badCode), room({ code: badCode }));
      batch.set(doc(store, 'rooms', badCode, 'players', 'alice'), player('alice'));
      await assertFails(batch.commit());
    }
  });

  test('cannot create a room without a host or a player without a room', async () => {
    const store = db('alice');
    await assertFails(setDoc(roomRef(store), room()));
    await assertFails(setDoc(playerRef(store, 'alice'), player('alice')));
    await assertFails(createRoom(env.unauthenticatedContext().firestore()));
    await assertFails(createRoom(db('no_profile'), { hostId: 'no_profile' }, {}, 'no_profile'));
  });

  for (const [label, overrides] of [
    ['forged rank', { rank: 'Diamond' }], ['forged username', { username: 'carol_name' }],
    ['forged uid', { uid: 'carol' }], ['client joinedAt', { joinedAt: Timestamp.fromMillis(1) }],
    ['extra score', { score: 100 }],
  ]) {
    test(`denies player ${label} on room creation and join`, async () => {
      await assertFails(createRoom(db('alice'), {}, overrides));
      await seedRoom();
      await assertFails(joinRoom(db('bob'), 'bob', 2, overrides));
    });
  }

  test('requires every player field and binds rank to the current trusted profile', async () => {
    const store = db('alice');
    for (const field of Object.keys(player('alice'))) {
      const data = player('alice');
      delete data[field];
      const batch = writeBatch(store);
      batch.set(roomRef(store), room());
      batch.set(playerRef(store, 'alice'), data);
      await assertFails(batch.commit());
    }
    await env.withSecurityRulesDisabled((ctx) => updateDoc(userRef(ctx.firestore(), 'alice'), { dawgRank: 'Silver' }));
    await assertFails(createRoom(store));
    await assertSucceeds(createRoom(store, {}, { rank: 'Silver' }));
  });

  test('joins twice up to capacity, then rejects the fourth without partial writes', async () => {
    await seedRoom();
    await assertSucceeds(joinRoom(db('bob'), 'bob', 2));
    await assertSucceeds(joinRoom(db('carol'), 'carol', 3));
    await assertFails(joinRoom(db('dave'), 'dave', 4));
    const store = db('alice');
    assert.equal((await getDoc(roomRef(store))).data().playerCount, 3);
    assert.equal((await getDocs(collection(store, 'rooms', code, 'players'))).size, 3);
    assert.equal((await getDoc(playerRef(store, 'dave'))).exists(), false);
  });

  test('concurrent transactions cannot overfill the last slot', async () => {
    await seedRoom(['alice', 'bob']);
    const results = await Promise.allSettled(['carol', 'dave'].map(async (uid) => {
      const store = db(uid);
      await runTransaction(store, async (tx) => {
        const snapshot = await tx.get(roomRef(store));
        // Intentionally omit the Android capacity guard: the rules must enforce it.
        tx.set(playerRef(store, uid), player(uid));
        tx.update(roomRef(store), { playerCount: snapshot.data().playerCount + 1 });
      });
    }));
    assert.equal(results.filter((r) => r.status === 'fulfilled').length, 1);
    const failure = results.find((r) => r.status === 'rejected');
    assert.equal(failure.reason.code, 'permission-denied');
    assert.equal((await getDoc(roomRef(db('alice')))).data().playerCount, 3);
    assert.equal((await getDocs(collection(db('alice'), 'rooms', code, 'players'))).size, 3);
  });

  test('orphan joins, count-only increments, wrong deltas and forged extra members fail', async () => {
    await seedRoom();
    const bob = db('bob');
    await assertFails(setDoc(playerRef(bob, 'bob'), player('bob')));
    await assertFails(updateDoc(roomRef(bob), { playerCount: 2 }));
    await assertFails(joinRoom(bob, 'bob', 1));
    await assertFails(joinRoom(bob, 'bob', 3));
    await assertFails(joinRoom(bob, 'bob', 2, {}, { capacity: 4 }));
    const batch = writeBatch(bob);
    batch.set(playerRef(bob, 'bob'), player('bob'));
    batch.set(playerRef(bob, 'carol'), player('carol'));
    batch.update(roomRef(bob), { playerCount: 2 });
    await assertFails(batch.commit());
  });

  test('existing members cannot increase count or rewrite their cached identity', async () => {
    await seedRoom(['alice', 'bob']);
    const bob = db('bob');
    await assertFails(updateDoc(roomRef(bob), { playerCount: increment(1) }));
    await assertFails(joinRoom(bob, 'bob', 3));
    await assertFails(updateDoc(playerRef(bob, 'bob'), { username: 'fake_name' }));
    await assertFails(updateDoc(playerRef(bob, 'bob'), { rank: 'Diamond' }));
    await assertFails(updateDoc(userRef(bob, 'bob'), { dawgRank: 'Diamond' }));
  });

  for (const changes of [
    { name: 'Renamed' }, { isPublic: false }, { capacity: 2 }, { hostId: 'bob' },
    { status: 'studying' }, { battleMaterialId: 'private' }, { battleMemberIds: ['alice', 'bob'] },
  ]) {
    test(`host cannot mutate ${Object.keys(changes).join(', ')} or attach battle fields`, async () => {
      await seedRoom(['alice', 'bob']);
      await assertFails(updateDoc(roomRef(db('alice')), changes));
    });
  }

  test('non-host leave decrements once, host leave transfers to an existing member', async () => {
    await seedRoom(['alice', 'bob', 'carol']);
    await assertSucceeds(leaveRoom(db('carol'), 'carol', 2));
    await assertSucceeds(leaveRoom(db('alice'), 'alice', 1, 'bob'));
    const saved = (await getDoc(roomRef(db('bob')))).data();
    assert.equal(saved.hostId, 'bob');
    assert.equal(saved.playerCount, 1);
    assert.equal((await getDocs(collection(db('bob'), 'rooms', code, 'players'))).size, 1);
  });

  test('last host must remove both room and own membership atomically', async () => {
    await seedRoom();
    const store = db('alice');
    await assertFails(deleteDoc(roomRef(store)));
    await assertFails(deleteDoc(playerRef(store, 'alice')));
    await assertSucceeds(leaveRoom(store, 'alice', 0));
    assert.equal((await getDoc(roomRef(store))).exists(), false);
    await env.withSecurityRulesDisabled(async (ctx) => {
      assert.equal((await getDoc(playerRef(ctx.firestore(), 'alice'))).exists(), false);
    });
  });

  test('host cannot delete a populated room, keep host after leaving, or transfer to an outsider', async () => {
    await seedRoom(['alice', 'bob']);
    const store = db('alice');
    await assertFails(deleteDoc(roomRef(store)));
    await assertFails(leaveRoom(store, 'alice', 0));
    await assertFails(leaveRoom(store, 'alice', 1));
    await assertFails(leaveRoom(store, 'alice', 1, 'carol'));
    await assertFails(leaveRoom(store, 'alice', 1, 'alice'));
    await assertFails(updateDoc(roomRef(store), { hostId: 'bob' }));
    await assertFails(leaveRoom(store, 'alice', 2, 'bob'));
  });

  test('cannot delete a player without a decrement, decrement without a delete, or evict others', async () => {
    await seedRoom(['alice', 'bob', 'carol']);
    const bob = db('bob');
    await assertFails(deleteDoc(playerRef(bob, 'bob')));
    await assertFails(updateDoc(roomRef(bob), { playerCount: 2 }));
    await assertFails(leaveRoom(bob, 'bob', 1));
    await assertFails(leaveRoom(db('dave'), 'dave', 2));
    await assertFails(leaveRoom(db('alice'), 'bob', 2));
    await assertFails(leaveRoom(bob, 'bob', 2, 'carol'));
  });

  test('cannot transfer to a newly inserted member during host departure', async () => {
    await seedRoom(['alice', 'bob']);
    const store = db('alice');
    const batch = writeBatch(store);
    batch.delete(playerRef(store, 'alice'));
    batch.set(playerRef(store, 'carol'), player('carol'));
    batch.update(roomRef(store), { playerCount: 1, hostId: 'carol' });
    await assertFails(batch.commit());
  });

  test('public discovery query and private invite/member reads follow Android access paths', async () => {
    await seedRoom();
    const bob = db('bob');
    await assertSucceeds(getDocs(query(collection(bob, 'rooms'), where('isPublic', '==', true))));
    await assertFails(getDocs(collection(bob, 'rooms')));
    await assertSucceeds(getDocs(collection(bob, 'rooms', code, 'players')));
    await env.withSecurityRulesDisabled((ctx) => updateDoc(roomRef(ctx.firestore()), { isPublic: false }));
    await assertSucceeds(getDoc(roomRef(bob))); // private code lookup
    await assertFails(getDocs(collection(bob, 'rooms', code, 'players')));
    await assertFails(getDoc(playerRef(bob, 'alice')));
    await assertSucceeds(joinRoom(bob, 'bob', 2));
    await assertSucceeds(getDocs(query(collection(bob, 'rooms', code, 'players'), orderBy('joinedAt'))));
    await assertFails(getDoc(roomRef(env.unauthenticatedContext().firestore())));
  });

  test('private invite join transaction can probe only its own membership before joining', async () => {
    await seedRoom(['alice'], { isPublic: false });
    const store = db('bob');
    await assertFails(getDoc(playerRef(store, 'alice')));
    await assertFails(getDocs(collection(store, 'rooms', code, 'players')));
    await assertSucceeds(runTransaction(store, async (tx) => {
      const savedRoom = await tx.get(roomRef(store));
      const ownPlayer = await tx.get(playerRef(store, 'bob'));
      assert.equal(ownPlayer.exists(), false);
      tx.set(playerRef(store, 'bob'), player('bob'));
      tx.update(roomRef(store), { playerCount: savedRoom.data().playerCount + 1 });
    }));
    assert.equal((await getDoc(roomRef(store))).data().playerCount, 2);
    await assertSucceeds(getDocs(collection(store, 'rooms', code, 'players')));
  });

  for (const status of ['studying', 'settling', 'finished']) {
    test(`${status}: Admin battle fields readable, all client membership/state writes denied`, async () => {
      await seedRoom(['alice', 'bob'], {
        status, battleMemberIds: ['alice', 'bob'], battleMaterialId: 'material-private',
        battleTopic: 'Math', battleDurationSeconds: 1500, battleStartPage: 1,
      });
      const alice = db('alice');
      assert.deepEqual((await getDoc(roomRef(alice))).data().battleMemberIds, ['alice', 'bob']);
      await assertSucceeds(getDocs(collection(alice, 'rooms', code, 'players')));
      await assertFails(joinRoom(db('carol'), 'carol', 3));
      await assertFails(updateDoc(roomRef(alice), { status: 'waiting' }));
      await assertFails(updateDoc(roomRef(alice), { battleMemberIds: ['alice'] }));
      await assertFails(updateDoc(playerRef(alice, 'alice'), { rank: 'Diamond' }));
      await assertFails(deleteDoc(playerRef(alice, 'alice')));
      await assertFails(leaveRoom(alice, 'alice', 1, 'bob'));
      await assertFails(leaveRoom(alice, 'alice', 0));
      await assertFails(deleteDoc(roomRef(alice)));
    });
  }

  test('battle room count one still cannot be deleted by a client', async () => {
    await seedRoom(['alice'], { status: 'studying' });
    await assertFails(leaveRoom(db('alice'), 'alice', 0));
  });

  test('guests can wait with honest profile identity; backend must reject guest battle starts', async () => {
    await seedRoom();
    await assertSucceeds(joinRoom(db('guest'), 'guest', 2));
    await assertFails(updateDoc(roomRef(db('guest')), { status: 'studying' }));
  });
});

describe('canonical friend requests, transition-bound acceptance and symmetric removal', () => {
  test('sender writes the canonical profile-bound request and recipient can query/decline', async () => {
    await pendingRequest();
    const bob = db('bob');
    await assertSucceeds(getDocs(query(collection(bob, 'friendRequests'), where('toUid', '==', 'bob'))));
    await assertSucceeds(getDoc(requestRef(db('alice'))));
    await assertSucceeds(getDocs(query(collection(db('alice'), 'friendRequests'),
      where('fromUid', '==', 'alice'), where('toUid', '==', 'bob'))));
    await assertFails(getDoc(requestRef(db('carol'))));
    await assertFails(getDocs(collection(bob, 'friendRequests')));
    await assertSucceeds(updateDoc(requestRef(bob), { status: 'declined' }));
    await assertFails(accept(bob));
  });

  for (const [label, overrides] of [
    ['sender uid', { fromUid: 'carol' }], ['sender username', { fromUsername: 'carol_name' }],
    ['recipient username', { toUsername: 'carol_name' }], ['nonexistent recipient', { toUid: 'unknown' }],
    ['guest recipient', { toUid: 'guest', toUsername: 'guest_name' }],
    ['self request', { toUid: 'alice', toUsername: 'alice_name' }],
    ['accepted creation', { status: 'accepted' }], ['extra privileged field', { admin: true }],
    ['old timestamp', { createdAt: Timestamp.fromMillis(1) }], ['invalid recipient type', { toUid: 42 }],
  ]) {
    test(`rejects forged request ${label}`, async () => {
      const data = friendRequest('alice', 'bob', overrides);
      await assertFails(setDoc(doc(db('alice'), 'friendRequests', `${data.fromUid}_${data.toUid}`), data));
    });
  }

  test('requires the canonical ID and every request field', async () => {
    const store = db('alice');
    await assertFails(setDoc(doc(store, 'friendRequests', 'random-id'), friendRequest()));
    for (const field of Object.keys(friendRequest())) {
      const data = friendRequest();
      delete data[field];
      await assertFails(setDoc(requestRef(store), data));
    }
  });

  test('guest sender and anonymous token with a forged non-guest profile are rejected', async () => {
    await assertFails(setDoc(requestRef(db('guest'), 'guest', 'bob'), friendRequest('guest', 'bob')));
    await assertFails(setDoc(requestRef(db('alice', 'anonymous')), friendRequest()));
    await assertFails(setDoc(requestRef(env.unauthenticatedContext().firestore()), friendRequest()));
  });

  test('recipient-only status update freezes all identity fields and timestamps', async () => {
    await pendingRequest();
    await assertFails(updateDoc(requestRef(db('alice')), { status: 'declined' }));
    await assertFails(updateDoc(requestRef(db('carol')), { status: 'declined' }));
    await assertFails(updateDoc(requestRef(db('bob', 'anonymous')), { status: 'declined' }));
    for (const [field, value] of Object.entries({
      fromUid: 'carol', toUid: 'carol', fromUsername: 'fake_name',
      toUsername: 'fake_name', createdAt: serverTimestamp(), privileged: true,
    })) {
      await assertFails(updateDoc(requestRef(db('bob')), { status: 'declined', [field]: value }));
    }
    await assertFails(updateDoc(requestRef(db('bob')), { status: 'unknown' }));
    await assertFails(updateDoc(requestRef(db('bob')), { status: 'pending' }));
  });

  test('accept requires both exact edges and the status transition in the same transaction', async () => {
    await pendingRequest();
    const bob = db('bob');
    await assertFails(updateDoc(requestRef(bob), { status: 'accepted' }));
    const halfBatch = writeBatch(bob);
    halfBatch.update(requestRef(bob), { status: 'accepted' });
    halfBatch.set(edgeRef(bob, 'bob', 'alice'), { uid: 'alice' });
    await assertFails(halfBatch.commit());
    await assertSucceeds(accept(bob));
    assert.equal((await getDoc(requestRef(bob))).data().status, 'accepted');
    assert.equal((await getDoc(edgeRef(bob, 'bob', 'alice'))).data().uid, 'alice');
    assert.equal((await getDoc(edgeRef(db('alice'), 'alice', 'bob'))).data().uid, 'bob');
    await assertFails(getDoc(edgeRef(db('carol'), 'alice', 'bob')));
  });

  test('acceptance works in the reverse canonical direction', async () => {
    await pendingRequest('bob', 'alice');
    await assertSucceeds(accept(db('alice'), 'bob', 'alice'));
  });

  test('the Android read-then-write acceptance transaction succeeds', async () => {
    await pendingRequest();
    const store = db('bob');
    await assertSucceeds(runTransaction(store, async (tx) => {
      const saved = await tx.get(requestRef(store));
      assert.equal(saved.data().toUid, 'bob');
      assert.equal(saved.data().status, 'pending');
      tx.set(edgeRef(store, 'bob', 'alice'), { uid: 'alice' });
      tx.set(edgeRef(store, 'alice', 'bob'), { uid: 'bob' });
      tx.update(requestRef(store), { status: 'accepted' });
    }));
  });

  for (const [label, overrides] of [
    ['forged sender name', { fromUsername: 'forged_name' }],
    ['forged recipient name', { toUsername: 'forged_name' }],
    ['extra field', { admin: true }], ['missing timestamp', { createdAt: null }],
    ['self request', { fromUid: 'bob', fromUsername: 'bob_name' }],
  ]) {
    test(`cannot accept or update a malformed legacy pending request: ${label}`, async () => {
      await env.withSecurityRulesDisabled((ctx) =>
        setDoc(requestRef(ctx.firestore()), friendRequest('alice', 'bob', overrides)));
      await assertFails(accept(db('bob')));
      await assertFails(updateDoc(requestRef(db('bob')), { status: 'declined' }));
    });
  }

  test('sender, third party and forged edge data cannot accept', async () => {
    await pendingRequest();
    await assertFails(accept(db('alice')));
    await assertFails(accept(db('carol')));
    await assertFails(accept(db('bob'), 'alice', 'bob', { uid: 'carol' }));
    await assertFails(accept(db('bob'), 'alice', 'bob', { isAdmin: true }));
    await assertFails(setDoc(edgeRef(db('bob'), 'bob', 'alice'), { uid: 'alice' }));
  });

  test('cannot create edges with no request or with a newly created accepted request', async () => {
    const bob = db('bob');
    const batch = writeBatch(bob);
    batch.set(requestRef(bob), friendRequest('alice', 'bob', { status: 'accepted' }));
    batch.set(edgeRef(bob, 'alice', 'bob'), { uid: 'bob' });
    batch.set(edgeRef(bob, 'bob', 'alice'), { uid: 'alice' });
    await assertFails(batch.commit());
    await assertFails(setDoc(edgeRef(bob, 'bob', 'bob'), { uid: 'bob' }));
  });

  test('single-sided removal and third-party removal fail; either participant may batch-remove', async () => {
    await pendingRequest();
    await assertSucceeds(accept(db('bob')));
    await assertFails(deleteDoc(edgeRef(db('alice'), 'alice', 'bob')));
    await assertFails(removeFriend(db('carol')));
    await assertSucceeds(removeFriend(db('alice')));
    assert.equal((await getDoc(edgeRef(db('alice'), 'alice', 'bob'))).exists(), false);
    assert.equal((await getDoc(edgeRef(db('bob'), 'bob', 'alice'))).exists(), false);
  });

  test('old accepted request cannot replay friendship after symmetric removal', async () => {
    await pendingRequest();
    const bob = db('bob');
    await assertSucceeds(accept(bob));
    await assertSucceeds(removeFriend(bob));
    assert.equal((await getDoc(requestRef(bob))).data().status, 'accepted');
    await assertFails(accept(bob));
    const batch = writeBatch(bob);
    batch.set(edgeRef(bob, 'alice', 'bob'), { uid: 'bob' });
    batch.set(edgeRef(bob, 'bob', 'alice'), { uid: 'alice' });
    await assertFails(batch.commit());
  });

  test('cannot rewrite accepted edges or send a new request while still friends', async () => {
    await pendingRequest();
    await assertSucceeds(accept(db('bob')));
    await assertFails(updateDoc(edgeRef(db('bob'), 'bob', 'alice'), { uid: 'carol' }));
    await assertFails(setDoc(edgeRef(db('bob'), 'bob', 'alice'), { uid: 'alice' }));
    await assertSucceeds(deleteDoc(requestRef(db('alice'))));
    await assertFails(setDoc(requestRef(db('alice')), friendRequest()));
  });

  test('fresh request and fresh recipient acceptance can re-add after removal', async () => {
    await pendingRequest();
    await assertSucceeds(accept(db('bob')));
    await assertSucceeds(removeFriend(db('alice')));
    await assertSucceeds(deleteDoc(requestRef(db('alice'))));
    await pendingRequest();
    await assertSucceeds(accept(db('bob')));
  });

  test('a pending reciprocal request may authorize fresh acceptance after unfriend, never replay', async () => {
    await pendingRequest();
    await pendingRequest('bob', 'alice');
    await assertSucceeds(accept(db('bob')));
    await assertFails(accept(db('alice'), 'bob', 'alice'));
    await assertSucceeds(removeFriend(db('alice')));
    await assertSucceeds(accept(db('alice'), 'bob', 'alice'));
  });

  test('only request participants can delete a request', async () => {
    await pendingRequest();
    await assertFails(deleteDoc(requestRef(db('carol'))));
    await assertSucceeds(deleteDoc(requestRef(db('bob'))));
  });
});

describe('Storage private material and backend-only objects', () => {
  const paths = [
    'backend/materials/private-one/original', 'backend/materials/private-one/parsed.json',
    'materials/alice/private.pdf', 'users/alice/materials/private.txt',
    'rooms/ABC123/material.pdf', 'public/material.pdf', 'backend/sessions/private.json',
  ];
  for (const path of paths) {
    test(`Admin can store ${path}; all client reads, sharing and writes fail`, async () => {
      const bytes = new TextEncoder().encode('private study material');
      await env.withSecurityRulesDisabled(async (ctx) => {
        const target = ref(ctx.storage(bucket), path);
        await uploadBytes(target, bytes, { contentType: 'application/pdf' });
        const downloaded = new Uint8Array(await getBytes(target));
        assert.deepEqual(downloaded, bytes);
      });
      for (const ctx of [context('alice'), context('bob'), context('guest'), env.unauthenticatedContext()]) {
        const target = ref(ctx.storage(bucket), path);
        await assertFails(getBytes(target));
        await assertFails(getMetadata(target));
        await assertFails(getDownloadURL(target));
        await assertFails(uploadBytes(target, bytes));
        await assertFails(updateMetadata(target, { customMetadata: { firebaseStorageDownloadTokens: 'public-token' } }));
        await assertFails(deleteObject(target));
        await assertFails(listAll(ref(ctx.storage(bucket), path.substring(0, path.lastIndexOf('/')))));
      }
    });
  }

  test('cannot create a new public or private material path', async () => {
    for (const path of ['public/new.txt', 'materials/alice/new.pdf', 'arbitrary/new.txt']) {
      await assertFails(uploadBytes(ref(context('alice').storage(bucket), path), new Uint8Array([1, 2, 3])));
    }
  });
});
