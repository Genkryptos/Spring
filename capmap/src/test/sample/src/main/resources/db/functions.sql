-- Called every night
CREATE OR REPLACE FUNCTION archive_orders(days integer) RETURNS void AS
$$
BEGIN
    INSERT INTO order_archive SELECT * FROM orders
    WHERE status = 'CANCELLED' AND changed < now() - days * interval '1 day';
    DELETE FROM orders WHERE status = 'CANCELLED' AND changed < now() - days * interval '1 day';
END;
$$ LANGUAGE plpgsql;
CREATE ROLE archiver PASSWORD 'FAKE-role';
