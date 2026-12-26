import argparse
import importlib
import sys

from .orders import OrderService, place_order
from .store import MemoryStore


PLUGINS = {"audit": ("shop.audit", "Audit"), "log": "shop.nightly"}


def plugin(name):
    module, cls = PLUGINS[name]
    getattr(importlib.import_module(module), cls)().run()


def order(args):
    plugin("audit")
    place_order(args.amount)


def export(args):
    print(OrderService(MemoryStore()).export(args.kind))


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(required=True)
    p = sub.add_parser("order")
    p.add_argument("--amount", type=int, required=True)
    p.set_defaults(func=order)
    p = sub.add_parser("export")
    p.add_argument("--kind", choices=["csv"])
    p.set_defaults(func=export)
    args = parser.parse_args()
    if not args:
        sys.exit("Nothing to do")
    args.func(args)
