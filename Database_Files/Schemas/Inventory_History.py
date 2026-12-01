from pydantic import BaseModel, ConfigDict
from datetime import datetime

class InventoryHistory(BaseModel):
    item_id: int
    item_barcode: str
    item_name: str
    quantity: int
    action: str
    timestamp: datetime
    history_id: int | None = None
    user_id: int | None = None
    username: str | None = None

class InventoryHistoryResponse(InventoryHistory):
    model_config = ConfigDict(from_attributes=True)
    history_id: int

class InventoryHistoryCreate(InventoryHistory):
    pass

class InventoryHistoryUpdate(InventoryHistory):
    pass
