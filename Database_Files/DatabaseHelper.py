
from sqlalchemy import select
from history_migration import migrate_inventory_history_actors
from history_association import association_candidates
from sqlalchemy.orm import Session

from Database import Base, engine
from Models.Inventory import InventoryModel
from Models.Inventory_History import InventoryHistoryModel
from Models.User import UserModel
from Models.Access_History import AccessHistoryModel

from Schemas.Inventory import InventoryCreate, InventoryUpdate, InventoryResponse
from Schemas.Inventory_History import InventoryHistory, InventoryHistoryCreate, InventoryHistoryResponse, InventoryHistoryUpdate
from Schemas.Users import User, UserCreate, UserUpdate, UserResponse, UserLogin
from Schemas.Access_History import AccessHistory, AccessHistoryCreate, AccessHistoryUpdate, AccessHistoryDelete, AccessHistoryResponse



def create_tables() -> None:
    Base.metadata.create_all(bind=engine)
    migrate_inventory_history_actors(engine)


def _history_actor(db: Session, user_id: int | None) -> tuple[int | None, str | None]:
    if user_id is None:
        return None, None
    if isinstance(user_id, bool) or not isinstance(user_id, int) or user_id <= 0:
        raise ValueError("Inventory actor must be a positive user ID")
    user = db.execute(select(UserModel.user_id, UserModel.username).where(
        UserModel.user_id == user_id
    )).one_or_none()
    if user is None:
        raise ValueError(f"Inventory actor {user_id} does not exist")
    return user.user_id, user.username


def _inventory_result(db, item, commit):
    db.flush()
    result = InventoryResponse.model_validate(item)
    if commit:
        db.commit()
    return result


def _capture_history(db, item, action, user_id, history_events):
    event = record_history(db, item, action, user_id=user_id)
    if history_events is not None:
        history_events.append(event)


def create_inventory(db: Session, item: InventoryCreate, user_id: int | None = None,
                     *, commit=True, history_events=None) -> InventoryResponse:
    _history_actor(db, user_id)
    if item.quantity <= 0:
        raise ValueError("Initial inventory quantity must be greater than zero")
    inventory_item = InventoryModel(item_name=item.item_name or "", quantity=item.quantity,
                                    item_barcode=item.item_barcode)
    db.add(inventory_item)
    db.flush()
    _capture_history(db, inventory_item, "add", user_id, history_events)
    return _inventory_result(db, inventory_item, commit)


def add_to_inventory(db: Session, item_id: int, quantity: int, user_id: int | None = None,
                     *, commit=True, history_events=None) -> InventoryResponse | None:
    if quantity < 0:
        raise ValueError("Quantity to add cannot be negative")
    return change_inventory_quantity(db, item_id, quantity, user_id,
                                     commit=commit, history_events=history_events)


def remove_from_inventory(db: Session, item_id: int, quantity: int, user_id: int | None = None,
                          *, commit=True, history_events=None) -> InventoryResponse | None:
    if quantity < 0:
        raise ValueError("Quantity to remove cannot be negative")
    return change_inventory_quantity(db, item_id, -quantity, user_id,
                                     commit=commit, history_events=history_events)


def change_inventory_quantity(db: Session, item_id: int, quantity_change: int,
                              user_id: int | None = None, *, commit=True,
                              history_events=None) -> InventoryResponse | None:
    _history_actor(db, user_id)
    inventory_item = db.get(InventoryModel, item_id)
    if inventory_item is None:
        return None
    if quantity_change == 0:
        return InventoryResponse.model_validate(inventory_item)
    new_quantity = inventory_item.quantity + quantity_change
    if new_quantity < 0:
        raise ValueError("Cannot remove more items than are in the safe")
    inventory_item.quantity = new_quantity
    _capture_history(db, inventory_item, "add" if quantity_change > 0 else "remove",
                     user_id, history_events)
    return _inventory_result(db, inventory_item, commit)


def get_inventory(db: Session, item_id: int) -> InventoryResponse | None:
    item = db.get(InventoryModel, item_id)
    return None if item is None else InventoryResponse.model_validate(item)


def get_all_inventory(db: Session) -> list[InventoryResponse]:
    statement = select(InventoryModel).order_by(InventoryModel.item_id)
    return [InventoryResponse.model_validate(item) for item in db.scalars(statement)]


def update_inventory(db: Session, item_id: int, item: InventoryUpdate,
                     user_id: int | None = None, *, commit=True,
                     history_events=None) -> InventoryResponse | None:
    _history_actor(db, user_id)
    if item.quantity < 0:
        raise ValueError("Inventory quantity cannot be negative")
    inventory_item = db.get(InventoryModel, item_id)
    if inventory_item is None:
        return None
    quantity_change = item.quantity - inventory_item.quantity
    name = inventory_item.item_name if item.item_name is None else item.item_name
    if (quantity_change == 0 and name == inventory_item.item_name
            and item.item_barcode == inventory_item.item_barcode):
        return InventoryResponse.model_validate(inventory_item)
    inventory_item.item_name = name or ""
    inventory_item.quantity = item.quantity
    inventory_item.item_barcode = item.item_barcode
    if quantity_change != 0:
        _capture_history(db, inventory_item, "add" if quantity_change > 0 else "remove",
                         user_id, history_events)
    return _inventory_result(db, inventory_item, commit)


def delete_inventory(db: Session, item_id: int, user_id: int | None = None,
                     *, commit=True, history_events=None) -> InventoryResponse | None:
    _history_actor(db, user_id)
    inventory_item = db.get(InventoryModel, item_id)
    if inventory_item is None:
        return None
    result = InventoryResponse.model_validate(inventory_item)
    _capture_history(db, inventory_item, "delete", user_id, history_events)
    db.delete(inventory_item)
    db.flush()
    if commit:
        db.commit()
    return result


def get_inventory_history(db: Session, item_id: int | None = None) -> list[InventoryHistoryResponse]:
    statement = select(InventoryHistoryModel)
    if item_id is not None:
        statement = statement.where(InventoryHistoryModel.item_id == item_id)
    statement = statement.order_by(InventoryHistoryModel.timestamp, InventoryHistoryModel.history_id)
    result = [InventoryHistoryResponse.model_validate(item) for item in db.scalars(statement)]
    missing_actors = [item for item in result if item.user_id is None and not item.username]
    if missing_actors:
        accesses = [dict(user_id=actor, changes_made=changes) for actor, changes in
                    db.execute(select(AccessHistoryModel.user_id, AccessHistoryModel.changes_made))]
        evidence = association_candidates([item.model_dump() for item in missing_actors], accesses)
        for item in missing_actors:
            link = evidence.get(item.history_id, {})
            if link.get("can_resolve"):
                # Enrich the response only. Keep original audit rows unchanged.
                item.user_id, item.username = link["user_id"], link["username"]
    # A pre-existing actor ID can be resolved without guessing an actor for null IDs.
    missing_names = {item.user_id for item in result if item.user_id and not item.username}
    if missing_names:
        names = dict(db.execute(select(UserModel.user_id, UserModel.username).where(
            UserModel.user_id.in_(missing_names)
        )).all())
        for item in result:
            if item.user_id and not item.username:
                item.username = names.get(item.user_id)
    return result


def record_history(db: Session, item: InventoryModel, action: str,
                   user_id: int | None = None) -> InventoryHistoryResponse:
    actor_id, actor_name = _history_actor(db, user_id)
    event = InventoryHistoryModel(item_id=item.item_id, item_barcode=item.item_barcode,
                                  item_name=item.item_name or "", quantity=item.quantity,
                                  action=action, user_id=actor_id, username=actor_name)
    db.add(event)
    db.flush()
    return InventoryHistoryResponse.model_validate(event)


def create_user(db: Session, user: UserCreate) -> UserResponse:
    db_user = UserModel(
        username=user.username,
        email=user.email,
        password = user.password,
        isAdmin=user.isAdmin,
        hasOpenDoorPrivilege=user.hasOpenDoorPrivilege,
    )
    db.add(db_user)
    db.commit()
    db.refresh(db_user)
    return UserResponse.model_validate(db_user)

def get_user(db: Session, user_id: int) -> UserResponse | None:
    user = db.get(UserModel, user_id)
    if user is None:
        return user
    user = UserResponse.model_validate(user)
    user.password = None
    return user

def get_user_by_username(db: Session, username: str) -> UserResponse | None:
    print("\n========== USER LOOKUP DEBUG ==========")

    print("Username received:", repr(username))

    # Check database contents
    users = db.scalars(select(UserModel)).all()

    print("Number of users:", len(users))

    for user in users:
        print(
            "ID:", user.user_id,
            "| Username:", repr(user.username)
        )

    # Perform username lookup
    statement = select(UserModel).where(
        UserModel.username == username
    )

    db_user = db.scalars(statement).first()

    print("Lookup result:", db_user)

    print("=======================================\n")

    return db_user

def get_all_users(db: Session) -> list[UserResponse]:
    statement = select(UserModel).order_by(UserModel.user_id)
    return [UserResponse.model_validate(item) for item in db.scalars(statement)]

def update_user(db: Session, user_id: int, user: UserUpdate) -> UserResponse | None:
    db_user = db.get(UserModel, user_id)
    if db_user is None:
        return None

    db_user.username = user.username
    db_user.email = user.email
    db_user.isAdmin = user.isAdmin
    db_user.hasOpenDoorPrivilege = user.hasOpenDoorPrivilege

    if user.password is not None:
        db_user.password = user.password

    db.commit()
    db.refresh(db_user)
    return UserResponse.model_validate(db_user)

def update_user_password(db: Session, user_id: int, new_password: str) -> UserResponse | None:
    db_user = db.get(UserModel, user_id)
    if db_user is None:
        return None

    db_user.password = new_password
    db.commit()
    db.refresh(db_user)
    return UserResponse.model_validate(db_user)

def update_user_privileges(db: Session, user_id: int, isAdmin: bool, hasOpenDoorPrivilege: bool) -> UserResponse | None:
    db_user = db.get(UserModel, user_id)
    if db_user is None:
        return None

    db_user.isAdmin = isAdmin
    db_user.hasOpenDoorPrivilege = hasOpenDoorPrivilege
    db.commit()
    db.refresh(db_user)
    return UserResponse.model_validate(db_user)

def delete_user(db: Session, user_id: int) -> bool:
    db_user = db.get(UserModel, user_id)
    if db_user is None:
        return False

    db.delete(db_user)
    db.commit()
    return True

def verify_login(db: Session, user: UserLogin) -> bool:
    db_user = get_user_by_username(db, user.username)
    if db_user is None:
        return None #set like this to differenciate an inexistent user from a wrong password
    return db_user.password == user.password

def create_access_history(db: Session, access_history: AccessHistoryCreate,
                          *, commit=True) -> AccessHistoryResponse:

    changes = [
        change.model_dump(mode="json")
        for change in access_history.changes_made
    ]
    
    db_access_history = AccessHistoryModel(
        user_id=access_history.user_id,
        changes_made= changes,
        timestamp=access_history.timestamp,
    )
    db.add(db_access_history)
    db.flush()
    result = AccessHistoryResponse.model_validate(db_access_history)
    if commit:
        db.commit()
    return result


def get_access_history(db: Session, access_id: int) -> AccessHistoryResponse | None:
    item = db.get(AccessHistoryModel, access_id)
    if item is None:
        return item
    return AccessHistoryResponse.model_validate(item)

def get_all_access_history(db: Session) -> list[AccessHistoryResponse]:
    statement = select(AccessHistoryModel).order_by(AccessHistoryModel.timestamp)
    return [AccessHistoryResponse.model_validate(item) for item in list(db.scalars(statement))]

def update_access_history(db: Session, access_id: int, access_history: AccessHistoryUpdate) -> AccessHistoryResponse | None:

    changes = [
        change.model_dump(mode="json")
        for change in access_history.changes_made
    ]
    
    db_access_history = db.get(AccessHistoryModel, access_id)
    if db_access_history is None:
        return None

    db_access_history.user_id = access_history.user_id
    db_access_history.changes_made = changes
    db_access_history.timestamp = access_history.timestamp

    db.commit()
    db.refresh(db_access_history)
    return AccessHistoryResponse.model_validate(db_access_history)

def get_access_history_by_user(db: Session, user_id: int) -> list[AccessHistoryResponse]:
    statement = select(AccessHistoryModel).where(AccessHistoryModel.user_id == user_id).order_by(AccessHistoryModel.timestamp)
    return [AccessHistoryResponse.model_validate(item) for item in list(db.scalars(statement))]
