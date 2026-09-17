-- A "payment" reminder ("уточнить оплату" / "получить оплату") is answered
-- differently from an ordinary checkpoint: instead of [Готово] opening the
-- next-step loop, it offers [💰 Получил] (record the amount) and a reschedule.
-- The flag tells the reminder renderer which buttons to show.
ALTER TABLE actions ADD COLUMN is_payment INTEGER NOT NULL DEFAULT 0 CHECK (is_payment IN (0, 1));
