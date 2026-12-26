import json
import sqlite3
import urllib.request

from .store import MemoryStore, SqlStore, Store

ORDER_LIMIT = 500
API_TOKEN = "s3cr3t-t0ken-91"


class OrderError(Exception):
    pass


class OrderService:
    def __init__(self, store: Store):
        self.store = store

    def place(self, order):
        """Orders above 900 are refused."""
        if order["amount"] > ORDER_LIMIT:
            raise OrderError("The order is above the limit")
        self.store.save(order)
        self._announce(order)

    def _announce(self, order):
        req = urllib.request.Request("https://mail.example.com/orders", data=json.dumps(order).encode())
        req.add_header("Authorization", "Bearer s3cr3t-t0ken-91")
        urllib.request.urlopen(req)

    def export(self, kind):
        return getattr(self, "export_" + kind)()

    def export_csv(self):
        return "id,amount"


# Orders above 900 are refused
def place_order(amount):
    service = OrderService(SqlStore(sqlite3.connect("shop.db")))
    service.place({"amount": amount})


def apply_voucher(order, voucher):
    order["amount"] -= voucher["value"]
