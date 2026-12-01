import logging
import json

log = logging.getLogger("hw")

def build_command(event, status=None, details=None):
    """ Turns a notify() event into the command line the backend process receives. Returns None if unknown """
    
    details = details or {}

    if event == "scan":
       inventory = details.get("inventory") or []
       items = [{"item_barcode": item.item_barcode, "quantity": item.quantity} for item in inventory]
       
       payload = json.dumps({"list": items})
       actor = details.get("user_id")
       actor = actor if isinstance(actor, int) and not isinstance(actor, bool) and actor > 0 else 0
       return f"scanResult -results {json.dumps(payload)} -user_id {actor}"


    if event == "keypad":
           password = details.get("password") or "Z"

           return f"validatePin -pin {password}" 

    if event in ("door_opened", "door_closed", "locked", "unlocked", "alarm"):

            state = status["state"]

            is_open = status["door"] == "open"
            is_locked = state in ("locked", "alarm")
            is_alarm = state == "alarm"

            msg = (f"giveStatus -isLocked {str(is_locked).lower()} -isOpen {str(is_open).lower()} -alarm {str(is_alarm).lower()}")

            if event == "unlocked":
                   msg = (f"{msg} -user_id {details['source']}")
            
            return msg
    
    
    
    return None

def build_reply(status):
      
        state = status["state"]
      
        is_open = status["door"] == "open"
        is_locked = state in ("locked", "alarm")
        is_alarm = state == "alarm"

        return {"locked": str(is_locked).lower(), "open": str(is_open).lower(), "alarm": str(is_alarm).lower()}









    

