from .orders import OrderService
from .store import MemoryStore

if __name__ == "__main__":
    OrderService(MemoryStore()).place({"amount": 1})
