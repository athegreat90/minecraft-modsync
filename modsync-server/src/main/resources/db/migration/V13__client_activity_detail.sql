-- Why a client's last automatic pass stayed pending or failed, as the client reported it. Optional, so an older client
-- that sends nothing leaves it empty, and an older server never reads it.
ALTER TABLE client_instance_inventory
  ADD COLUMN activity_detail VARCHAR(300) NULL;
