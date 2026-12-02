// The sample data of the MongoDB test server, run by the image's shell as the root user.
const hoori = db.getSiblingDB('hoori');
// mongosh stores a whole number as Int32, the legacy shell as a double unless it is NumberInt.
const int = NumberInt;

hoori.customers.insertMany([
  { _id: int(1), name: 'Ada', email: 'ada@example.com', born: ISODate('1815-12-10T00:00:00Z'),
    tags: ['math', 'poetry'], address: { city: 'London', zip: 'W1' } },
  { _id: int(2), name: 'Grace', email: null, born: ISODate('1906-12-09T00:00:00Z'),
    tags: ['navy'] },
  { _id: int(3), name: 'Edsger', born: ISODate('1930-05-11T00:00:00Z'), score: NumberLong(42) },
]);
hoori.customers.createIndex({ email: 1 }, { unique: true, sparse: true });
hoori.customers.createIndex({ name: 'text', tags: 'text' });

const orders = [];
for (let i = 1; i <= 250; i++) {
  orders.push({ _id: int(i), customer: int((i % 3) + 1), total: NumberDecimal(String(i * 1.5)),
    items: int(i % 5), paid: i % 2 === 0 });
}
hoori.orders.insertMany(orders);
hoori.orders.createIndex({ customer: 1 });
hoori.orders.createIndex({ customer: 1, total: -1 }, { partialFilterExpression: { paid: true } });
hoori.orders.createIndex({ expiresAt: 1 }, { expireAfterSeconds: 3600 });

hoori.createView('paid_orders', 'orders', [{ $match: { paid: true } }]);
hoori.createCollection('empty');

// A user defined in hoori, not in admin, who logs in with hoori as the authentication database.
hoori.createUser({
  user: 'reader',
  // mongosh has process.env, the legacy mongo shell of images before 6.0 _getEnv.
  pwd: typeof process === 'undefined'
    ? _getEnv('MONGO_INITDB_ROOT_PASSWORD') : process.env.MONGO_INITDB_ROOT_PASSWORD,
  roles: [{ role: 'read', db: 'hoori' }],
});
