class Audit:
    def run(self):
        with open("audit.log", "a") as log:
            log.write("order")
