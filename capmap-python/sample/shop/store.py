class Store:
    def save(self, order):
        raise NotImplementedError


class SqlStore(Store):
    def __init__(self, db):
        self.db = db

    def save(self, order):
        self.db.execute("INSERT INTO orders VALUES (?)", (order["amount"],))


class MemoryStore(Store):
    def __init__(self):
        self.orders = []

    def save(self, order):
        self.orders.append(order)
